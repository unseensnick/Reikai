package reikai.translate

import reikai.domain.translate.CachedChapter
import reikai.domain.translate.MemoryTranslationCache
import reikai.domain.translate.NoPendingCarries
import reikai.domain.translate.TranslationCacheRepository
import reikai.domain.translate.TranslationFilesStub

/** The app's own storage, counting the paid answers it [kept]: one sent for and not counted here was dropped. */
class CountedStorage(private val rows: MemoryTranslationCache = MemoryTranslationCache()) {
    var kept = 0
        private set

    /** As on a full phone ([MemoryTranslationCache.full]). */
    var full by rows::full

    private val cache = object : TranslationCacheRepository by rows {
        override suspend fun putPaid(entries: Map<String, String>, chapter: CachedChapter?, paidAt: Long) {
            kept += entries.size
            rows.putPaid(entries, chapter, paidAt)
        }
    }

    private val files = object : TranslationFilesStub() {
        override suspend fun read(chapter: TranslatedChapter, to: String) = emptyMap<String, String>()
        override suspend fun write(chapter: TranslatedChapter, to: String, entries: Map<String, String>) = true
    }

    val storage = TranslationStorage(cache, files, NoPendingCarries)
}
