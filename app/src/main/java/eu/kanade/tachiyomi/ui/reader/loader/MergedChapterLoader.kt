package eu.kanade.tachiyomi.ui.reader.loader

import android.content.Context
import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.data.download.DownloadProvider
import eu.kanade.tachiyomi.ui.reader.model.ReaderChapter
import eu.kanade.tachiyomi.ui.reader.setting.ReaderPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.job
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
    // The reader's own scope, so a fetch still running when the reader closes is cancelled with it
    private val scope: CoroutineScope,
    // A chapter whose fetch finished after every caller had stopped waiting, which only the viewer can still use
    private val onOrphaned: (ReaderChapter) -> Unit,
) {

    // One fetch per chapter: a step to the chapter a preload is fetching waits on that fetch rather than
    // starting a second one, since two would write one ReaderChapter's loader and state in turn. A caller
    // whose own job is cancelled stops waiting; the fetch goes on for whoever still needs it.
    private class Fetch(val result: Deferred<Unit>, val fromSource: Boolean) {
        var waiters = 0
    }

    private val inFlight = HashMap<Long, Fetch>()

    // Concurrent: a chapter switch and a preload for two members load at once. getOrPut may then build
    // a loader twice, which is harmless, since a ChapterLoader holds no state of its own.
    private val loaders = ConcurrentHashMap<Long, ChapterLoader>()

    suspend fun loadChapter(chapter: ReaderChapter, fromSource: Boolean = false) {
        val id = chapter.chapter.id
        var fetch: Fetch
        while (true) {
            fetch = synchronized(inFlight) {
                inFlight.getOrPut(id) { Fetch(fetchAsync(chapter, fromSource), fromSource) }.also { it.waiters++ }
            }
            // A reload from the source never takes a copy fetched from a download or the cache
            if (!fromSource || fetch.fromSource) break
            synchronized(inFlight) { fetch.waiters-- }
            fetch.result.join()
        }
        try {
            fetch.result.await()
        } finally {
            synchronized(inFlight) { fetch.waiters-- }
        }
    }

    /** Waits for a fetch of [chapter] in flight to end, whatever its outcome; a reload empties the chapter after. */
    suspend fun awaitIdle(chapter: ReaderChapter) {
        val fetch = synchronized(inFlight) { inFlight[chapter.chapter.id] } ?: return
        fetch.result.join()
    }

    private fun fetchAsync(chapter: ReaderChapter, fromSource: Boolean): Deferred<Unit> = scope.async(Dispatchers.IO) {
        try {
            // The reader may let go of the chapter mid-fetch, which recycles its loader: its pages can then never
            // load, so whoever still waits gets it loaded again, and nobody finds it marked loaded.
            do {
                loaderFor(chapter.chapter.mangaId).loadChapter(chapter, fromSource)
            } while (wasLetGo(chapter) && !endUnloaded(chapter))
        } finally {
            // Only its own entry: a fetch that ended unloaded is out already, and another may have started since
            val orphaned = synchronized(inFlight) {
                val id = chapter.chapter.id
                inFlight[id]?.result === coroutineContext.job && inFlight.remove(id)?.waiters == 0
            }
            if (orphaned && chapter.state is ReaderChapter.State.Loaded) onOrphaned(chapter)
        }
    }

    // A release recycles the page loader and resets the state, which the fetch it could not stop then marks loaded
    private fun wasLetGo(chapter: ReaderChapter) =
        chapter.state is ReaderChapter.State.Loaded && chapter.pageLoader == null

    /** Ends [chapter]'s fetch with nothing loaded, unless a caller waits; at once, so none can join it in between. */
    private fun endUnloaded(chapter: ReaderChapter): Boolean = synchronized(inFlight) {
        if ((inFlight[chapter.chapter.id]?.waiters ?: 0) > 0) return false
        chapter.state = ReaderChapter.State.Wait
        inFlight.remove(chapter.chapter.id)
        true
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
