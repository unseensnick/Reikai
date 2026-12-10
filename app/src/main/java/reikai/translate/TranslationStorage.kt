package reikai.translate

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import reikai.domain.translate.TranslationCacheRepository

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

    fun session() = current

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
    suspend fun delete(chapters: List<TranslatedChapter>): Boolean = chapters.map { files.delete(it) }.all { it }

    /** Takes [chapters]' finished marks away, leaving their files, for chapters translated again. */
    suspend fun unfinish(chapters: List<TranslatedChapter>) = chapters.forEach { files.unfinish(it) }

    /** Of [chapters], those translated whole into [to], each with its name translated, blank for none. */
    suspend fun finished(chapters: List<TranslatedChapter>, to: String) = files.finished(chapters, to)

    /** Forgets which of [series]' chapters were translated whole, so each is marked again once translated again. */
    suspend fun dropFinished(series: TranslatedSeries) = files.dropFinished(series)

    val finishedChanges get() = files.finishedChanges

    inner class Session internal constructor(private val since: Int) {
        suspend fun get(keys: Collection<String>) = cache.get(keys)

        suspend fun read(chapter: TranslatedChapter, to: String) = files.read(chapter, to)

        suspend fun put(entries: Map<String, String>) = write { cache.put(entries) }

        suspend fun write(chapter: TranslatedChapter, to: String, entries: Map<String, String>) =
            write { files.write(chapter, to, entries) }

        suspend fun finish(chapter: TranslatedChapter, to: String, name: String?) =
            write { files.finish(chapter, to, name) }

        private suspend fun write(block: suspend () -> Unit) = writing.withLock { if (generation == since) block() }
    }
}
