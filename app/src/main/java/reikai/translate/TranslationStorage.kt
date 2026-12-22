package reikai.translate

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import reikai.domain.entry.EntryId
import reikai.domain.entry.storedType
import reikai.domain.library.StoredType
import reikai.domain.local.MovedChapter
import reikai.domain.local.PendingCarries
import reikai.domain.translate.TranslationCacheRepository
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Every stored translation, the cache and the storage folder, which every writer reaches through a [Session] taken as
 * its work starts. Answers are keyed by what was sent, so nothing a key holds can make them miss: Translate again and
 * Delete translation [forget] them instead, and Clear translations deletes both and starts a new generation, so a
 * session taken before the clear ended has every later write dropped.
 */
@Inject
@SingleIn(AppScope::class)
class TranslationStorage(
    private val cache: TranslationCacheRepository,
    private val files: TranslationFiles,
    private val pending: PendingCarries = PendingCarries.NONE,
) {

    @Volatile private var generation = 0

    // Every write and every read of what a forget deletes, so a forget is never seen half done
    private val writing = Mutex()

    // One per generation, so the writes a job makes in one keep together
    @Volatile private var current = Session(0)

    // The decision each chapter's pages in a language were last planned under, with the stamp of that plan
    private val plannedPages = ConcurrentHashMap<Pair<ChapterKey, String>, Pair<Long, String>>()
    private val planStamps = AtomicLong()

    // The stamp of each chapter's and each series' last forget, by its ChapterKey or EntryId
    private val forgotten = ConcurrentHashMap<Any, Long>()

    fun session() = current

    /**
     * A stamp for a plan about to read what it keys by, later than every one handed out before; taken under the lock a
     * delete holds, so a plan never reads what a delete under way is still removing.
     */
    suspend fun planStamp() = writing.withLock { planStamps.incrementAndGet() }

    /**
     * Records [decision] as what [chapter]'s pages in [to] are planned under, before any run under it writes, unless a
     * plan begun after [stamp] recorded first, so a run planned earlier keeps nothing rather than replace a later page.
     */
    fun planPages(chapter: TranslatedChapter, to: String, decision: String, stamp: Long) {
        plannedPages.merge(chapter.key to to, stamp to decision) { held, new -> maxOf(held, new, BY_STAMP) }
    }

    private fun forgottenAt(chapter: TranslatedChapter) =
        maxOf(forgotten[chapter.key] ?: 0, forgotten[chapter.series] ?: 0)

    /** Deletes every stored translation; false when some of the storage folder's could not be deleted. */
    suspend fun clear(): Boolean = writing.withLock {
        cache.clear()
        val whole = files.clearAll()
        generation += 1
        current = Session(generation)
        whole
    }

    /**
     * Ends [chapters]' stored translations for Translate again and Delete translation: every run planned before keeps
     * nothing more, [stop] is told under the same lock, then the cache rows their units files list or were stored for
     * go, and their files with them (units, pages, read records, finished marks). False when a file stays. Before all
     * that, under the same lock, [retire] is handed those of [chapters] the folder keeps anything of, so a write landing
     * meanwhile cannot slip past it.
     */
    suspend fun forget(
        chapters: List<TranslatedChapter>,
        retire: suspend (List<TranslatedChapter>) -> Unit = {},
        stop: () -> Unit,
    ): Boolean = forgetting(chapters.map { it.key }, { retire(files.keeping(chapters)) }, stop) {
        val carried = chapters.groupBy {
            it.owner
        }.flatMap { (owner, own) -> dropCarries(owner, own.map { it.chapterUrl }) }
        cache.forget(files.storedKeys(chapters + carried), chapters.map { it.cached })
        files.delete(chapters + carried)
    }

    /** [forget] for every chapter of [series], whose folder may no longer be found ([owner] null). */
    suspend fun forget(
        series: EntryId,
        owner: TranslatedSeries?,
        retire: suspend () -> Unit = {},
        stop: () -> Unit,
    ): Boolean = forgetting(listOf(series), retire, stop) {
        val carried = owner?.let { dropCarries(it, null) }.orEmpty()
        cache.forget(
            owner?.let { files.storedKeys(it) }.orEmpty() + files.storedKeys(carried),
            emptyList(),
            listOf(series.storedType to series.rawId),
        )
        (owner?.let { files.deleteSeries(it) } ?: true) and (carried.isEmpty() || files.delete(carried))
    }

    // The chapters local moves were still to carry into [owner]'s chapters at [urls] (every one where null), whose files
    // are deleted with theirs, or a later replay would bring the deleted translation back
    private suspend fun dropCarries(owner: TranslatedSeries, urls: List<String>?): List<TranslatedChapter> =
        pending.dropLeadingTo(owner.series.storedType, owner.series.rawId, urls).map {
            TranslatedSeries.local(owner.series.storedType, it.fromOwner, it.fromSeries).chapter(0L, "", it.fromUrl)
        }

    /**
     * Carries a local move's [moved] chapters' files to where their rows went, under the lock a forget takes, so the two
     * never meet half made.
     */
    suspend fun carry(type: StoredType, moved: List<MovedChapter>): Boolean = writing.withLock {
        files.move(
            moved.map {
                TranslatedSeries.local(type, it.fromOwner, it.fromSeries).chapter(0L, "", it.fromUrl) to
                    TranslatedSeries.local(type, it.toOwner, it.toSeries).chapter(0L, "", it.toUrl)
            },
        )
    }

    private suspend fun forgetting(
        keys: List<Any>,
        retire: suspend () -> Unit,
        stop: () -> Unit,
        delete: suspend () -> Boolean,
    ) = writing.withLock {
        retire()
        stop()
        // Stamped once the delete is done; a plan waits for the lock to take its own, so it reads what the delete left
        delete().also {
            val stamp = planStamps.incrementAndGet()
            keys.forEach { key -> forgotten[key] = stamp }
        }
    }

    /** Of [chapters], those the storage folder keeps anything of, every one of a series whose folder cannot vouch. */
    suspend fun keeping(chapters: List<TranslatedChapter>): List<TranslatedChapter> = files.keeping(chapters)

    /** Of [chapters], those translated whole into [to], each with its name translated, blank for none. */
    suspend fun finished(chapters: List<TranslatedChapter>, to: String) = files.finished(chapters, to)

    val finishedChanges get() = files.finishedChanges

    private companion object {
        val BY_STAMP = compareBy<Pair<Long, String>> { it.first }
    }

    inner class Session internal constructor(private val since: Int) {
        /**
         * [keys] as the cache holds them; only those stored for [chapter] where it is named. Reads take no lock, so none
         * waits on a write's folder I/O: what a read finds is only kept again through a write, which is fenced.
         */
        suspend fun get(keys: Collection<String>, chapter: TranslatedChapter? = null) =
            if (chapter == null) cache.get(keys) else cache.get(keys, chapter.cached)

        suspend fun read(chapter: TranslatedChapter, to: String) = files.read(chapter, to)

        /** Stores [entries] no chapter owns (a title), dropped after Clear translations; false when dropped. */
        suspend fun put(entries: Map<String, String>): Boolean = writing.withLock {
            (generation == since).also { if (it) cache.put(entries) }
        }

        /** Stores [entries] as [chapter]'s, while its run, planned at [stamp], [isCurrent]; false when dropped. */
        suspend fun put(entries: Map<String, String>, chapter: TranslatedChapter, stamp: Long): Boolean =
            writing.withLock { isCurrent(chapter, stamp).also { if (it) cache.put(entries, chapter.cached) } }

        /** Merges [entries] into [chapter]'s file while its run [isCurrent]. */
        suspend fun write(chapter: TranslatedChapter, to: String, entries: Map<String, String>, stamp: Long) =
            writing.withLock {
                if (isCurrent(chapter, stamp)) files.write(chapter, to, entries)
            }

        /**
         * True when the record changed; false when its run is no longer [isCurrent], so Delete translation or Translate
         * again during the name's request is not undone by the run they stopped.
         */
        suspend fun finish(chapter: TranslatedChapter, to: String, name: String?, stamp: Long): Boolean =
            writing.withLock { isCurrent(chapter, stamp) && files.finish(chapter, to, name) }

        /**
         * Page [index] of [chapter] kept under [key], else under [legacy], its key from before pages were keyed by what
         * was sent, which is then kept under [key] in its place, as it was paid for, while its run, planned at [stamp],
         * [isCurrent]: a page read as Delete translation ran is never kept again after it.
         */
        suspend fun readPage(
            chapter: TranslatedChapter,
            to: String,
            index: Int,
            key: String,
            legacy: String? = null,
            stamp: Long = Long.MIN_VALUE,
        ) = files.readPage(chapter, to, index, key).orLegacy(legacy) { old ->
            files.readPage(chapter, to, index, old).also { found ->
                found.fold({ it }, { null }, { null })?.let { bytes ->
                    refile(chapter, stamp) { current -> files.writePage(chapter, to, index, key, bytes, current) }
                }
            }
        }

        /** Keeps page [index] of [chapter], made under [decision], while its run [isCurrent]; else SUPERSEDED. */
        suspend fun writePage(
            chapter: TranslatedChapter,
            to: String,
            index: Int,
            key: String,
            stamp: Long,
            decision: String,
            bytes: ByteArray,
        ): PageWrite = keepPage(chapter, to, stamp, decision) { files.writePage(chapter, to, index, key, bytes, it) }

        /** Page [index]'s read record under [key], else under [legacy], by [readPage]'s rules. */
        suspend fun readRecord(
            chapter: TranslatedChapter,
            to: String,
            index: Int,
            key: String,
            legacy: String? = null,
            stamp: Long = Long.MIN_VALUE,
        ) = files.readRecord(chapter, to, index, key).orLegacy(legacy) { old ->
            files.readRecord(chapter, to, index, old).also { found ->
                found.fold({ it }, { null }, { null })?.let { bytes ->
                    refile(chapter, stamp) { current -> files.writeRecord(chapter, to, index, key, bytes, current) }
                }
            }
        }

        // A legacy file found is kept under its new key like any write, so a forget since its run was planned refuses it
        private suspend fun refile(
            chapter: TranslatedChapter,
            stamp: Long,
            write: suspend (isCurrent: () -> Boolean) -> PageWrite,
        ) {
            val _ = writing.withLock { write { isCurrent(chapter, stamp) } }
        }

        /** Keeps page [index]'s read record by [writePage]'s rules, so a superseded run keeps none. */
        suspend fun writeRecord(
            chapter: TranslatedChapter,
            to: String,
            index: Int,
            key: String,
            stamp: Long,
            decision: String,
            bytes: ByteArray,
        ): PageWrite = keepPage(chapter, to, stamp, decision) { files.writeRecord(chapter, to, index, key, bytes, it) }

        private suspend fun KeptPage.orLegacy(legacy: String?, read: suspend (String) -> KeptPage) =
            if (this == KeptPage.None && legacy != null) read(legacy) else this

        // Asked under the series' lock too, which a forget's file delete takes
        private suspend fun keepPage(
            chapter: TranslatedChapter,
            to: String,
            stamp: Long,
            decision: String,
            write: suspend (isCurrent: () -> Boolean) -> PageWrite,
        ): PageWrite = writing.withLock {
            write {
                isCurrent(chapter, stamp) &&
                    plannedPages[chapter.key to to]?.second.let { it == null || it == decision }
            }
        }

        /**
         * Whether a run of [chapter], planned at [stamp], may still keep what it made: no Clear translations since
         * this session began and no forget of the chapter or its series since the plan; a page or its record asks too
         * that no later plan of the chapter's pages replaced its decision (one never planned this run has none to
         * lose). Every write asks this one rule under [writing], so none keeps what Clear, Delete or Translate again
         * ended.
         */
        private fun isCurrent(chapter: TranslatedChapter, stamp: Long): Boolean =
            generation == since && stamp > forgottenAt(chapter)
    }
}
