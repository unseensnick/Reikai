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
 * its work starts. Answers are keyed by what was sent, so nothing a key holds can make them miss: Translate again
 * [renew]s a chapter, whose runs then read only what was kept for it since, and Delete translation [forget]s them, and Clear translations deletes both and starts a new generation, so a
 * session taken before the clear ended has every later write dropped.
 */
@Inject
@SingleIn(AppScope::class)
class TranslationStorage(
    private val cache: TranslationCacheRepository,
    private val files: TranslationFiles,
    private val pending: PendingCarries,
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

    // Chapters given Translate again, by ChapterKey, until one finishes whole or is deleted. Held in memory, so a restart
    // reads the old answers again rather than leave the chapter untranslated
    private val renewing = ConcurrentHashMap<ChapterKey, Renewal>()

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

    // By its chapter key, its series, or the address a local move carried it away from
    private fun forgottenAt(chapter: TranslatedChapter) =
        maxOf(endedAt(chapter), forgotten[chapter.owner to chapter.chapterUrl] ?: 0)

    // By what ended its answers rather than moved them: a delete, Translate again, of the chapter or its series
    private fun endedAt(chapter: TranslatedChapter) = maxOf(forgotten[chapter.key] ?: 0, forgotten[chapter.series] ?: 0)

    /** Deletes every stored translation; false when some of the storage folder's could not be deleted. */
    suspend fun clear(): Boolean = writing.withLock {
        cache.clear()
        val whole = files.clearAll()
        renewing.clear()
        generation += 1
        current = Session(generation)
        whole
    }

    /**
     * Translate again for [chapters]: every run planned before keeps nothing more, [stop] is told under the same lock,
     * and their finished marks go. Nothing is deleted: a run planned since reads only what was kept for its chapter
     * since, so it asks anew for every line and page, each new answer replacing the old one as it lands, and once the
     * chapter finishes whole its runs read every answer again, shared ones too. False when a mark stays.
     */
    suspend fun renew(chapters: List<TranslatedChapter>, stop: () -> Unit): Boolean = writing.withLock {
        stop()
        // One set for the chapters given it together, so a line they share is paid for once
        val fresh = ConcurrentHashMap.newKeySet<String>()
        chapters.forEach { renewing[it.key] = Renewal(it.series, fresh) }
        files.unfinish(chapters).also {
            val stamp = planStamps.incrementAndGet()
            chapters.forEach { forgotten[it.key] = stamp }
        }
    }

    /**
     * Ends [chapters]' stored translations for Delete translation: every run planned before keeps
     * nothing more, [stop] is told under the same lock, then the cache rows their units files list or were stored for
     * go, and their files with them (units, pages, read records, finished marks). False when a file stays. Before all
     * that, under the same lock, [retire] is handed every one of [chapters], since a run stopped before it kept a file
     * may have left old answers in the cache alone.
     */
    suspend fun forget(
        chapters: List<TranslatedChapter>,
        retire: suspend (List<TranslatedChapter>) -> Unit = {},
        stop: () -> Unit,
    ): Boolean = forgetting(chapters.map { it.key }, { retire(chapters) }, stop) {
        chapters.forEach { renewing.remove(it.key) }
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
        renewing.values.removeIf { it.series == series }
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
            it.from(owner.series.storedType)
        }

    /**
     * Carries a local move's [moved] chapters' files to where their rows went, under the lock a forget takes, so the two
     * never meet half made. A run of a chapter carried, planned at its old address, keeps nothing
     * more there and is told by [stop], so it plans again where the chapter landed.
     */
    suspend fun carry(
        type: StoredType,
        moved: List<MovedChapter>,
        stop: (reaches: (TranslatedChapter) -> Boolean) -> Unit,
    ): Boolean = writing.withLock {
        val left = moved.mapTo(HashSet()) { move -> move.from(type).let { it.owner to it.chapterUrl } }
        stop { (it.owner to it.chapterUrl) in left }
        files.move(moved.map { it.from(type) to it.to(type) }).also {
            val stamp = planStamps.incrementAndGet()
            left.forEach { forgotten[it] = stamp }
        }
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

    /** Of [chapters], those translated whole into [to], each with its name translated, blank for none. */
    suspend fun finished(chapters: List<TranslatedChapter>, to: String) = files.finished(chapters, to)

    val finishedChanges get() = files.finishedChanges

    private companion object {
        val BY_STAMP = compareBy<Pair<Long, String>> { it.first }
    }

    inner class Session internal constructor(private val since: Int) {
        /**
         * [keys] as the cache holds them, as [chapter]'s run reads them where it is named ([renew]). Reads take no lock, so
         * none waits on a write's folder I/O: what a read finds is only kept again through a write, which is fenced.
         */
        suspend fun get(keys: Collection<String>, chapter: TranslatedChapter? = null): Map<String, String> {
            val renewal = chapter?.let { renewing[it.key] } ?: return cache.get(keys)
            return cache.get(keys.filter(renewal::kept))
        }

        suspend fun read(chapter: TranslatedChapter, to: String): Map<String, String>? {
            val renewal = renewing[chapter.key] ?: return files.read(chapter, to)
            return files.read(chapter, to)?.filterKeys(renewal::kept)
        }

        /** Stores [entries] no chapter owns (a title), dropped after Clear translations; false when dropped. */
        suspend fun put(entries: Map<String, String>): Boolean = writing.withLock {
            (generation == since).also { if (it) cache.put(entries) }
        }

        /**
         * Stores [entries] as [chapter]'s, while its run, planned at [stamp], [isCurrent]; false when dropped. Planned
         * before a local move carried the chapter away, and ended by nothing else, they are kept for their text alone:
         * the user discarded nothing, and the run planned at the new address finds them free. Answered after Translate
         * again, they are new to every chapter it marked, which a run waiting on the same text reads.
         */
        suspend fun put(entries: Map<String, String>, chapter: TranslatedChapter, stamp: Long): Boolean =
            store(entries, chapter, stamp, paid = true)

        /** [put] for answers found kept elsewhere (a file, an old key): new to no chapter Translate again marked. */
        suspend fun refile(entries: Map<String, String>, chapter: TranslatedChapter, stamp: Long): Boolean =
            store(entries, chapter, stamp, paid = false)

        private suspend fun store(
            entries: Map<String, String>,
            chapter: TranslatedChapter,
            stamp: Long,
            paid: Boolean,
        ) = writing.withLock {
            val kept = when {
                isCurrent(chapter, stamp) -> {
                    cache.put(entries, chapter.cached)
                    renewing[chapter.key]?.keep(entries.keys)
                    true
                }
                generation == since && stamp > endedAt(chapter) -> {
                    cache.put(entries)
                    true
                }
                else -> false
            }
            if (kept && paid) renewing.values.forEach { it.keep(entries.keys) }
            kept
        }

        /** Merges [entries] into [chapter]'s file while its run [isCurrent]. */
        suspend fun write(chapter: TranslatedChapter, to: String, entries: Map<String, String>, stamp: Long) =
            writing.withLock {
                if (isCurrent(chapter, stamp)) {
                    files.write(chapter, to, entries)
                    renewing[chapter.key]?.keep(entries.keys)
                }
            }

        /**
         * True when the record changed; false when its run is no longer [isCurrent], so Delete translation or Translate
         * again during the name's request is not undone by the run they stopped.
         */
        suspend fun finish(chapter: TranslatedChapter, to: String, name: String?, stamp: Long): Boolean =
            writing.withLock {
                isCurrent(chapter, stamp) && files.finish(chapter, to, name).also { renewing.remove(chapter.key) }
            }

        /**
         * Page [index] of [chapter] kept under [key], else under [legacy], its key from before pages were keyed by what
         * was sent, which is then kept under [key] in its place, as it was paid for, by [writePage]'s rules for a run planned
         * at [stamp] under [decision]: one a delete or a later plan of the page replaced keeps nothing.
         */
        suspend fun readPage(
            chapter: TranslatedChapter,
            to: String,
            index: Int,
            key: String,
            legacy: String? = null,
            stamp: Long = Long.MIN_VALUE,
            decision: String = "",
        ) = renewed(chapter, pageId(to, index, key)) { files.readPage(chapter, to, index, key) } ?: files.readPage(
            chapter,
            to,
            index,
            key,
        ).orLegacy(legacy) { old ->
            files.readPage(chapter, to, index, old).also { found ->
                found.fold({ it }, { null }, { null })?.let { bytes ->
                    val _ =
                        keepPage(chapter, to, stamp, decision, pageId(to, index, key)) {
                            files.writePage(chapter, to, index, key, bytes, it)
                        }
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
        ): PageWrite = keepPage(chapter, to, stamp, decision, pageId(to, index, key)) {
            files.writePage(chapter, to, index, key, bytes, it)
        }

        /** Page [index]'s read record under [key], else under [legacy], by [readPage]'s rules. */
        suspend fun readRecord(
            chapter: TranslatedChapter,
            to: String,
            index: Int,
            key: String,
            legacy: String? = null,
            stamp: Long = Long.MIN_VALUE,
            decision: String = "",
        ) =
            renewed(chapter, recordId(to, index, key)) { files.readRecord(chapter, to, index, key) }
                ?: files.readRecord(
                    chapter,
                    to,
                    index,
                    key,
                ).orLegacy(legacy) { old ->
                    files.readRecord(chapter, to, index, old).also { found ->
                        found.fold({ it }, { null }, { null })?.let { bytes ->
                            val _ =
                                keepPage(chapter, to, stamp, decision, recordId(to, index, key)) {
                                    files.writeRecord(chapter, to, index, key, bytes, it)
                                }
                        }
                    }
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
        ): PageWrite = keepPage(chapter, to, stamp, decision, recordId(to, index, key)) {
            files.writeRecord(chapter, to, index, key, bytes, it)
        }

        private suspend fun KeptPage.orLegacy(legacy: String?, read: suspend (String) -> KeptPage) =
            if (this == KeptPage.None && legacy != null) read(legacy) else this

        // Asked under the series' lock too, which a forget's file delete takes
        private suspend fun keepPage(
            chapter: TranslatedChapter,
            to: String,
            stamp: Long,
            decision: String,
            id: String,
            write: suspend (isCurrent: () -> Boolean) -> PageWrite,
        ): PageWrite = writing.withLock {
            write {
                isCurrent(chapter, stamp) &&
                    plannedPages[chapter.key to to]?.second.let { it == null || it == decision }
            }.also { if (it == PageWrite.KEPT) renewing[chapter.key]?.keep(listOf(id)) }
        }

        // A chapter given Translate again reads only a page kept for it since, and never one from before pages were keyed
        // by what was sent; null where it was not
        private suspend fun renewed(chapter: TranslatedChapter, id: String, read: suspend () -> KeptPage): KeptPage? {
            val renewal = renewing[chapter.key] ?: return null
            return if (renewal.kept(id)) read() else KeptPage.None
        }

        private fun pageId(to: String, index: Int, key: String) = listOf("page", to, index, key).joinToString("\u0000")

        private fun recordId(to: String, index: Int, key: String) = listOf(
            "record",
            to,
            index,
            key,
        ).joinToString("\u0000")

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

// A local move's chapter where it was and where it went, as the storage folder finds them; its id and name name no file
private fun MovedChapter.from(type: StoredType) =
    TranslatedSeries.local(type, fromOwner, fromSeries).chapter(0L, "", fromUrl)

private fun MovedChapter.to(type: StoredType) = TranslatedSeries.local(type, toOwner, toSeries).chapter(0L, "", toUrl)

// What was kept since for a chapter given Translate again: cache and units keys, and page and record ids
private class Renewal(val series: EntryId, private val fresh: MutableSet<String>) {

    fun kept(id: String) = id in fresh

    fun keep(ids: Collection<String>) {
        fresh += ids
    }
}
