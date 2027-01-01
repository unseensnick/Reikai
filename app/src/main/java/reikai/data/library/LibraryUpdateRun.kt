package reikai.data.library

import dev.zacsweers.metro.Inject
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import logcat.LogPriority
import logcat.asLog
import logcat.logcat
import reikai.data.task.AppTask
import reikai.data.task.AppTaskProgress
import reikai.domain.download.SourceContacts
import reikai.domain.library.LibraryHiddenRepository
import reikai.domain.library.StoredType
import reikai.domain.library.contentType
import reikai.domain.manga.MangaMergeManager
import reikai.domain.merge.ChapterUnit
import reikai.domain.merge.MergedChapterUnitRepository
import reikai.domain.merge.NewChapterDownloads
import reikai.domain.merge.ReconcileMergedChapters
import reikai.domain.merge.collapseNewChapters
import reikai.domain.merge.countedCopiesOf
import reikai.domain.novel.NovelMergeManager
import reikai.domain.source.SourceKey
import tachiyomi.core.common.preference.getAndSet
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.library.service.LibraryPreferences
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * [runLibraryUpdate] over the graph's merge stitch and the shared Updates badge, for one [StoredType], shown
 * on the app-state banner for as long as it runs.
 */
@Inject
class LibraryUpdateRun(
    private val reconcileMergedChapters: ReconcileMergedChapters,
    private val mangaMergeManager: MangaMergeManager,
    private val novelMergeManager: NovelMergeManager,
    private val mergedChapterUnitRepository: MergedChapterUnitRepository,
    private val libraryPreferences: LibraryPreferences,
    private val appTaskProgress: AppTaskProgress,
    private val hiddenEntries: LibraryHiddenRepository,
    private val newChapterDownloads: NewChapterDownloads,
) {
    suspend operator fun <E, C> invoke(
        type: StoredType,
        entryId: (E) -> Long,
        chapterId: (C) -> Long,
        announce: suspend (List<Pair<E, List<C>>>) -> Unit,
        queueDownloads: suspend (List<Pair<E, List<C>>>) -> Unit,
        run: suspend (UpdateRunLedger<E, C>) -> Unit,
    ) {
        val task = if (type == StoredType.NOVELS) AppTask.NOVEL_UPDATE else AppTask.MANGA_UPDATE
        val mergeManager = if (type == StoredType.NOVELS) novelMergeManager else mangaMergeManager
        appTaskProgress.during(task) {
            runLibraryUpdate(
                afterPass = { reconcileMergedChapters.afterPass(it) },
                entryId = entryId,
                chapterId = chapterId,
                memberships = { mergeManager.memberships() },
                copiesOf = { mergedChapterUnitRepository.countedCopiesOf(type.contentType, it) },
                announce = announce,
                hidden = { hiddenEntries.subscribe(type).first() },
                countArrivals = libraryPreferences::addNewUpdates,
                queueDownloads = { downloads ->
                    val chapters = downloads.flatMap { (entry, chapters) -> chapters.map { entry to it } }
                    // These chapters are never new again, so a failed read queues them all.
                    val wanted = runCatching {
                        newChapterDownloads.among(type, chapters, { entryId(it.first) }, { chapterId(it.second) })
                    }
                        .onFailure { logcat(LogPriority.ERROR, it) { "Reading held chapters failed" } }
                        .getOrDefault(chapters)
                    if (wanted.isNotEmpty()) queueDownloads(wanted.groupBy({ it.first }, { it.second }).toList())
                },
                report = { done, total -> appTaskProgress.report(task, done, total) },
                run = run,
            )
        }
    }
}

/**
 * Adds [count] to the Updates badge. The manga, novel and gallery jobs run at once, and getAndSet is a separate
 * read and write, so the add holds the preference.
 */
fun LibraryPreferences.addNewUpdates(count: Int) {
    synchronized(newUpdatesCount) { newUpdatesCount.getAndSet { it + count } }
}

/**
 * How many of [arrivals], each an entry id and its new chapter count, the Updates badge counts: none of a [hidden]
 * entry's, nor of any entry sharing a merge group with one in [memberships] (entry to group, empty while merging is
 * off), since Updates and the library leave them out. Every update job counts through here, the gallery job included.
 */
suspend fun visibleArrivalCount(
    arrivals: List<Pair<Long, Int>>,
    hidden: suspend () -> Set<Long>,
    memberships: suspend () -> Map<Long, Long>,
): Int {
    if (arrivals.isEmpty()) return 0
    // A failed read counts every arrival, as before hiding left any out, rather than lose the count.
    val hiddenIds = runCatching { hiddenWithGroups(hidden(), memberships()) }
        .onFailure {
            logcat("LibraryUpdateRun", LogPriority.ERROR) {
                "Reading hidden series for the Updates badge failed: ${it.asLog()}"
            }
        }
        .getOrDefault(emptySet())
    return arrivals.filter { it.first !in hiddenIds }.sumOf { it.second }
}

/**
 * [hidden] widened to every entry sharing a merge group with one: the id-set form of
 * [reikai.presentation.library.isHiddenFromLibrary], pinned to it by HiddenFromLibraryTest. The Updates
 * feeds hold the same rule in SQL (mergeHiddenManga, getRecentNovelUpdatesWithFilters), pinned by
 * UpdatesFeedFilterConformanceTest.
 */
internal fun hiddenWithGroups(hidden: Set<Long>, memberships: Map<Long, Long>): Set<Long> {
    val hiddenGroups = hidden.mapNotNullTo(HashSet()) { memberships[it] }
    if (hiddenGroups.isEmpty()) return hidden
    return hidden + memberships.filterValues { it in hiddenGroups }.keys
}

/** What an update run gathered, entry by entry. The manga job fills it from five coroutines at once. */
class UpdateRunLedger<E, C>(private val report: (done: Int, total: Int) -> Unit) {
    internal val arrivals = CopyOnWriteArrayList<Pair<E, List<C>>>()
    internal val downloads = CopyOnWriteArrayList<Pair<E, List<C>>>()

    /** [entry] gained [newChapters], of which [toDownload] may be downloaded. */
    fun arrived(entry: E, newChapters: List<C>, toDownload: List<C>) {
        if (newChapters.isNotEmpty()) arrivals += entry to newChapters
        if (toDownload.isNotEmpty()) downloads += entry to toDownload
    }

    /** [done] of the run's [total] entries are checked, for the app-state banner's percent. */
    fun progressed(done: Int, total: Int) = report(done, total)
}

/**
 * Runs [check] over [entries] for an update, either content type: up to five sources at once, the biggest
 * first, and one entry at a time within a source, so no site takes two of the run's requests together. Each
 * check marks its source reached in [contacts] as it ends, so a chapter queued after waits out the delay.
 */
suspend fun <E> updateBySource(
    entries: List<E>,
    sourceOf: (E) -> SourceKey,
    contacts: SourceContacts,
    check: suspend (E) -> Unit,
) {
    val semaphore = Semaphore(UPDATE_SOURCE_LIMIT)
    coroutineScope {
        entries.groupBy(sourceOf).values
            .sortedByDescending { it.size }
            .map { inSource ->
                async {
                    semaphore.withPermit {
                        inSource.forEach {
                            ensureActive()
                            contacts.reaching(sourceOf(it)) { check(it) }
                        }
                    }
                }
            }
            .awaitAll()
    }
}

private const val UPDATE_SOURCE_LIMIT = 5

/**
 * The entries a pass over [total] of them is on right now, handed to [show] as each starts and ends, since
 * [updateBySource] runs several at once. Manga's workers keep the same list by hand, in upstream's shape.
 */
class UpdateProgressList<E>(private val total: Int, private val show: suspend (List<E>, Int, Int) -> Unit) {
    private val updating = CopyOnWriteArrayList<E>()
    private val done = AtomicInteger(0)

    // One read of the list: toList asks its size first, and throws where another source's entry leaves in between
    private fun snapshot(): List<E> = ArrayList(updating)

    suspend fun around(entry: E, block: suspend () -> Unit) {
        updating += entry
        show(snapshot(), done.get(), total)
        block()
        updating -= entry
        show(snapshot(), done.incrementAndGet(), total)
    }
}

/**
 * One library update run, for either content type: [run] fills the ledger, the merged stitch is
 * reconciled, and the arrivals are announced and counted one copy per merged chapter. A [hidden]
 * entry's arrivals are not counted on the Updates badge, since Updates leaves them out.
 * A run that ends early has written its chapters already, and they are never new again, so it
 * still counts and queues everything it fetched, uncollapsed.
 */
suspend fun <E, C> runLibraryUpdate(
    afterPass: suspend (pass: suspend () -> Unit) -> Unit,
    entryId: (E) -> Long,
    chapterId: (C) -> Long,
    memberships: suspend () -> Map<Long, Long>,
    copiesOf: suspend (chapterIds: List<Long>) -> List<ChapterUnit>,
    announce: suspend (List<Pair<E, List<C>>>) -> Unit,
    hidden: suspend () -> Set<Long>,
    countArrivals: (Int) -> Unit,
    queueDownloads: suspend (List<Pair<E, List<C>>>) -> Unit,
    report: (done: Int, total: Int) -> Unit,
    run: suspend (UpdateRunLedger<E, C>) -> Unit,
) {
    val ledger = UpdateRunLedger<E, C>(report)
    var counted: List<Pair<E, List<C>>>? = null
    try {
        afterPass { run(ledger) }
        if (ledger.arrivals.isNotEmpty()) {
            val arrivals = collapseNewChapters(
                ledger.arrivals.associate { (entry, chapters) -> entryId(entry) to chapters },
                memberships(),
                copiesOf,
                chapterId,
            )
            val announced = ledger.arrivals.mapNotNull { (entry, chapters) ->
                chapters.filter { chapterId(it) in arrivals.announced }.takeIf { it.isNotEmpty() }?.let { entry to it }
            }
            counted = announced
            if (announced.isNotEmpty()) announce(announced)
        }
    } finally {
        withContext(NonCancellable) {
            // The copies the run found eligible, not the announced ones: eligibility is per entry, so the copy
            // that may be downloaded is often not the one the stitch ranks first. NewChapterDownloads dedupes them.
            if (ledger.downloads.isNotEmpty()) queueDownloads(ledger.downloads)
            val count =
                visibleArrivalCount(
                    (counted ?: ledger.arrivals).map { entryId(it.first) to it.second.size },
                    hidden,
                    memberships,
                )
            if (count > 0) countArrivals(count)
        }
    }
}
