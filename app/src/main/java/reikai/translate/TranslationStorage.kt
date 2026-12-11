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
    suspend fun deleteUnits(chapters: List<TranslatedChapter>) = files.deleteUnits(chapters)

    /** Deletes the units files of every chapter of [series], once its epoch is new. */
    suspend fun deleteUnits(series: TranslatedSeries) = files.deleteUnits(series)

    /** Takes [chapters]' finished marks away, leaving their files, for chapters translated again. */
    suspend fun unfinish(chapters: List<TranslatedChapter>) = files.unfinish(chapters)

    /** Of [chapters], those translated whole into [to], each with its name translated, blank for none. */
    suspend fun finished(chapters: List<TranslatedChapter>, to: String) = files.finished(chapters, to)

    /** Forgets which of [series]' chapters were translated whole, so each is marked again once translated again. */
    suspend fun dropFinished(series: TranslatedSeries) = files.dropFinished(series)

    val finishedChanges get() = files.finishedChanges

    private companion object {
        val BY_STAMP = compareBy<Pair<Long, String>> { it.first }
    }

    inner class Session internal constructor(private val since: Int) {
        suspend fun get(keys: Collection<String>) = cache.get(keys)

        suspend fun read(chapter: TranslatedChapter, to: String) = files.read(chapter, to)

        suspend fun put(entries: Map<String, String>) = write { cache.put(entries) }

        suspend fun write(chapter: TranslatedChapter, to: String, entries: Map<String, String>) =
            write { files.write(chapter, to, entries) }

        /** True when the record changed; false after Clear translations, which drops it. */
        suspend fun finish(chapter: TranslatedChapter, to: String, name: String?): Boolean =
            writing.withLock { generation == since && files.finish(chapter, to, name) }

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
        ): PageWrite = writing.withLock {
            if (generation != since) return@withLock PageWrite.SUPERSEDED
            files.writePage(chapter, to, index, key, bytes) {
                // A chapter never planned this run has no newer page to lose
                plannedPages[chapter.key to to]?.let { it.second == decision } ?: true
            }
        }

        private suspend fun write(block: suspend () -> Unit) = writing.withLock { if (generation == since) block() }
    }
}
