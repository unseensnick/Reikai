package reikai.translate

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import reikai.domain.translate.TranslationCacheRepository
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Every stored translation, the cache and the storage folder, which every writer reaches through a [Session] taken as
 * its work starts. Clear translations deletes both, then starts a new generation, so a session taken before the
 * clear ended, a job that read the old file mid-clear included, has every later write dropped.
 */
@Inject
@SingleIn(AppScope::class)
class TranslationStorage(private val cache: TranslationCacheRepository, private val files: TranslationFiles) {

    @Volatile private var generation = 0
    private val writing = Mutex()

    // One per generation, so the writes a job makes in one keep together
    @Volatile private var current = Session(0)

    // The decision each chapter's pages in a language were last planned under, with the stamp of that plan
    private val plannedPages = ConcurrentHashMap<Pair<ChapterKey, String>, Pair<Long, String>>()
    private val planStamps = AtomicLong()

    // The stamp of each chapter's and each series' last new epoch, by its ChapterKey or EntryId
    private val renewals = ConcurrentHashMap<Any, Long>()

    // Each renewal taken back, by its key and stamp, to the one it had replaced
    private val takenBack = ConcurrentHashMap<Pair<Any, Long>, Long>()

    // Each chapter's last units write filed, by its stamp, so a delete for a renewal leaves what a later plan filed
    private val filed = ConcurrentHashMap<ChapterKey, Pair<Long, TranslatedChapter>>()

    fun session() = current

    /** A stamp for a plan about to read the settings, later than every one handed out before. */
    fun planStamp() = planStamps.incrementAndGet()

    /**
     * Records [decision] as what [chapter]'s pages in [to] are planned under, before any run under it writes, unless a
     * plan begun after [stamp] recorded first, so a run planned earlier keeps nothing rather than replace a later page.
     */
    fun planPages(chapter: TranslatedChapter, to: String, decision: String, stamp: Long) {
        plannedPages.merge(chapter.key to to, stamp to decision) { held, new -> maxOf(held, new, BY_STAMP) }
    }

    /**
     * Records [chapters]' epochs renewed, told under the database's writer once it holds the new ones, so a units write
     * from a plan stamped before (one that read the old epochs) is dropped and never writes back a file [deleteUnits]
     * took. Answers how to take it back, for a renewal whose transaction then rolled back.
     */
    fun renewed(chapters: Collection<TranslatedChapter>): () -> Unit = renewed(chapters.map { it.key })

    /** [renewed] for every chapter of [series]. */
    fun renewed(series: TranslatedSeries): () -> Unit = renewed(listOf(series.series))

    private fun renewed(keys: List<Any>): () -> Unit {
        val stamp = planStamp()
        val before = keys.distinct().associateWith { renewals.put(it, stamp) ?: NONE }
        return {
            before.forEach { (key, held) ->
                takenBack[key to stamp] = held
                // What stood before, past any renewal taken back meanwhile, which must not stand again; only ever an
                // older stamp, so the walk ends
                val standing = generateSequence(held) { prev -> takenBack[key to prev]?.takeIf { it < prev } }.last()
                if (standing == NONE) renewals.remove(key, stamp) else renewals.replace(key, stamp, standing)
            }
        }
    }

    private fun renewalOf(chapter: TranslatedChapter) = maxOf(renewals[chapter.key] ?: 0, renewals[chapter.series] ?: 0)

    private fun isCurrent(chapter: TranslatedChapter, stamp: Long) = stamp > renewalOf(chapter)

    private fun filedSinceRenewal(chapter: TranslatedChapter) = (filed[chapter.key]?.first ?: 0) > renewalOf(chapter)

    /** Deletes every stored translation; false when some of the storage folder's could not be deleted. */
    suspend fun clear(): Boolean = writing.withLock {
        cache.clear()
        val whole = files.clearAll()
        generation += 1
        current = Session(generation)
        whole
    }

    /**
     * Deletes [chapters]' files in the storage folder; false when some could not be deleted. Their units in the cache
     * are left to age out, since a caller gives the chapters a new epoch first, which no key held there has.
     */
    suspend fun delete(chapters: List<TranslatedChapter>): Boolean = files.delete(chapters)

    /** Deletes [chapters]' units files, which no key misses into once their epochs are new; their pages stay. */
    suspend fun deleteUnits(chapters: List<TranslatedChapter>) = writing.withLock {
        // One a plan under the new epochs filed since is left, its old units with it, or it would pay for them again
        files.deleteUnits(chapters.filterNot(::filedSinceRenewal))
    }

    /** Deletes the units files of every chapter of [series], once its epoch is new, but those filed since. */
    suspend fun deleteUnits(series: TranslatedSeries) = writing.withLock {
        val since = filed.values.map { it.second }.filter { it.series == series.series && filedSinceRenewal(it) }
        files.deleteUnits(series, keeping = since)
    }

    /** Takes [chapters]' finished marks away, leaving their files, for chapters translated again. */
    suspend fun unfinish(chapters: List<TranslatedChapter>) = files.unfinish(chapters)

    /** Of [chapters], those translated whole into [to], each with its name translated, blank for none. */
    suspend fun finished(chapters: List<TranslatedChapter>, to: String) = files.finished(chapters, to)

    /** Forgets which of [series]' chapters were translated whole, so each is marked again once translated again. */
    suspend fun dropFinished(series: TranslatedSeries) = files.dropFinished(series)

    val finishedChanges get() = files.finishedChanges

    private companion object {
        val BY_STAMP = compareBy<Pair<Long, String>> { it.first }

        // No renewal: stamps start at 1
        const val NONE = 0L
        val BY_STAMP_OF_CHAPTER = compareBy<Pair<Long, TranslatedChapter>> { it.first }
    }

    inner class Session internal constructor(private val since: Int) {
        suspend fun get(keys: Collection<String>) = cache.get(keys)

        suspend fun read(chapter: TranslatedChapter, to: String) = files.read(chapter, to)

        suspend fun put(entries: Map<String, String>) = write { cache.put(entries) }

        /**
         * Merges [entries] into [chapter]'s file, unless its plan, stamped [stamp], began before the chapter's epochs were
         * last renewed; checked under the lock [deleteUnits] takes, so nothing it deleted comes back.
         */
        suspend fun write(chapter: TranslatedChapter, to: String, entries: Map<String, String>, stamp: Long) =
            write {
                if (!isCurrent(chapter, stamp)) return@write
                files.write(chapter, to, entries)
                filed.merge(chapter.key, stamp to chapter) { held, new -> maxOf(held, new, BY_STAMP_OF_CHAPTER) }
            }

        /**
         * True when the record changed; false after Clear translations, which drops it, or when the plan, stamped
         * [stamp], began before the chapter's epochs were last renewed, as [write] refuses it: Delete translation or
         * Translate again during the name's request must not be undone by the run they stopped.
         */
        suspend fun finish(chapter: TranslatedChapter, to: String, name: String?, stamp: Long): Boolean =
            writing.withLock { generation == since && isCurrent(chapter, stamp) && files.finish(chapter, to, name) }

        suspend fun readPage(chapter: TranslatedChapter, to: String, index: Int, key: String) =
            files.readPage(chapter, to, index, key)

        /**
         * Keeps page [index] of [chapter], made under [decision], while that is still the chapter's latest plan; dropped
         * as [PageWrite.SUPERSEDED] after a later plan or Clear translations.
         */
        suspend fun writePage(
            chapter: TranslatedChapter,
            to: String,
            index: Int,
            key: String,
            decision: String,
            bytes: ByteArray,
        ): PageWrite = keepPage(chapter, to, decision) { files.writePage(chapter, to, index, key, bytes, it) }

        suspend fun readRecord(chapter: TranslatedChapter, to: String, index: Int, key: String) =
            files.readRecord(chapter, to, index, key)

        /** Keeps page [index]'s read record by [writePage]'s rules, so a superseded plan keeps none. */
        suspend fun writeRecord(
            chapter: TranslatedChapter,
            to: String,
            index: Int,
            key: String,
            decision: String,
            bytes: ByteArray,
        ): PageWrite = keepPage(chapter, to, decision) { files.writeRecord(chapter, to, index, key, bytes, it) }

        private suspend fun keepPage(
            chapter: TranslatedChapter,
            to: String,
            decision: String,
            write: suspend (isCurrent: () -> Boolean) -> PageWrite,
        ): PageWrite = writing.withLock {
            if (generation != since) return@withLock PageWrite.SUPERSEDED
            write {
                // A chapter never planned this run has no newer page to lose
                plannedPages[chapter.key to to]?.let { it.second == decision } ?: true
            }
        }

        private suspend fun write(block: suspend () -> Unit) = writing.withLock { if (generation == since) block() }
    }
}
