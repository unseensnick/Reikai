package eu.kanade.tachiyomi.ui.reader.loader

import android.content.Context
import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.data.download.DownloadProvider
import eu.kanade.tachiyomi.ui.reader.model.ReaderChapter
import eu.kanade.tachiyomi.ui.reader.setting.ReaderPreferences
import kotlinx.coroutines.CoroutineScope
import mihon.data.cache.ChapterCache
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.source.service.SourceManager
import java.util.concurrent.ConcurrentHashMap

/**
 * Merge-aware loader. Holds one Mihon [ChapterLoader] per merged source, keyed by the chapter's
 * own manga id, so a single reader session can load pages across the whole merge group. Each
 * delegate loader is built with that source's own manga + source, so Mihon's [ChapterLoader] and its
 * page loaders (download path, http) resolve correctly with no changes to them.
 *
 * When the manga is not merged this holds a single loader and behaves exactly like [ChapterLoader].
 */
class MergedChapterLoader(
    private val context: Context,
    private val downloadManager: DownloadManager,
    private val downloadProvider: DownloadProvider,
    private val chapterCache: ChapterCache,
    private val appScope: CoroutineScope,
    private val canLoadAhead: () -> Boolean,
    private val readerPreferences: ReaderPreferences,
    private val isBeingRead: (ReaderChapter) -> Boolean,
    private val mangaById: Map<Long, Manga>,
    private val sourceManager: SourceManager,
) {

    // Concurrent: a chapter switch and a preload for two members load at once. getOrPut may then build
    // a loader twice, which is harmless, since a ChapterLoader holds no state of its own.
    private val loaders = ConcurrentHashMap<Long, ChapterLoader>()

    suspend fun loadChapter(chapter: ReaderChapter, fromSource: Boolean = false) {
        loaderFor(chapter.chapter.mangaId).loadChapter(chapter, fromSource)
    }

    private suspend fun loaderFor(mangaId: Long): ChapterLoader = loaders.getOrPut(mangaId) {
        val manga = mangaById.getValue(mangaId)
        ChapterLoader(
            context,
            downloadManager,
            downloadProvider,
            chapterCache,
            appScope,
            canLoadAhead,
            readerPreferences,
            isBeingRead,
            manga,
            sourceManager.getOrStub(manga.source),
        )
    }
}
