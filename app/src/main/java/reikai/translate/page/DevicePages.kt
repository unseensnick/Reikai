package reikai.translate.page

import android.content.Context
import dev.zacsweers.metro.Inject
import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.data.download.DownloadProvider
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.ui.reader.loader.DownloadPageLoader
import eu.kanade.tachiyomi.ui.reader.loader.PageLoader
import eu.kanade.tachiyomi.ui.reader.model.ReaderChapter
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import reikai.data.local.pageLoader
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.source.local.LocalSource

/**
 * A loader of [chapter]'s pages on the device: downloaded (unless [fromSource] asks the source again), or a local
 * series'; null for a chapter only online. The reader's choice and translation's, which opens its own.
 * [given] can carry the title the series had when the reader opened.
 */
suspend fun onDevicePageLoader(
    context: Context,
    chapter: ReaderChapter,
    given: Manga,
    source: Source,
    downloadManager: DownloadManager,
    downloadProvider: DownloadProvider,
    fromSource: Boolean = false,
): PageLoader? {
    val manga = if (source is LocalSource) given else downloadManager.current(given)
    val access = if (source is LocalSource) null else downloadManager.readerAccess(manga, chapter)
    val dbChapter = chapter.chapter
    val downloaded = !fromSource && access?.readable(dbChapter.id) != false &&
        downloadManager.isChapterDownloadedOnDisk(
            dbChapter.name,
            dbChapter.scanlator,
            dbChapter.url,
            manga.title,
            source,
        )
    return when {
        downloaded -> DownloadPageLoader(context, chapter, manga, source, downloadManager, downloadProvider)
        source is LocalSource -> source.pageLoader(context, dbChapter)
        else -> null
    }
}

/**
 * A manga chapter's pages on the device, opened for translation alone, so its reads outlive the reader's own loader,
 * which the reader recycles as it likes.
 */
@Inject
class DevicePages(
    private val context: Context,
    private val sources: SourceManager,
    private val downloadManager: DownloadManager,
    private val downloadProvider: DownloadProvider,
) {
    /** A loader of [chapter]'s pages, downloaded or a local series'; null for a chapter only online. */
    suspend fun open(chapter: Chapter, manga: Manga): PageLoader? = onDevicePageLoader(
        context,
        ReaderChapter(chapter),
        manga,
        sources.getOrStub(manga.source),
        downloadManager,
        downloadProvider,
    )
}

/**
 * A chapter's pages on the device as [open] finds them, opened on the first page read again: most chapters are read
 * once while the reader shows them, and a kept page is never read again. Read only while its
 * [reikai.translate.SourceHold] is held, so [recycle], its last release, comes after every read.
 */
class DeviceChapter(private val open: suspend () -> PageLoader?) {
    private val opening = Mutex()

    @Volatile private var opened: Pair<PageLoader, List<ReaderPage>>? = null
    private var tried = false

    /** Page [index]'s image, or null when the chapter is not on the device or no longer has the [count] pages read. */
    suspend fun bytes(index: Int, count: Int): ByteArray? {
        val (loader, pages) = opening.withLock {
            if (!tried) {
                val loader = open()
                val pages = try {
                    loader?.getPages()
                } catch (e: Exception) {
                    loader?.recycle()
                    throw e
                }
                // Only once it answered, so a read cancelled while it opened leaves the next to open it
                tried = true
                if (loader != null && pages?.size == count) opened = loader to pages else loader?.recycle()
            }
            opened
        } ?: return null
        return loader.bytesOf(pages[index])
    }

    fun recycle() {
        opened?.first?.recycle()
    }
}

/** [page]'s image, loaded first, as a downloaded page is. */
suspend fun PageLoader.bytesOf(page: ReaderPage): ByteArray {
    loadPage(page)
    val stream = page.stream ?: error("A page on the device has no image")
    return stream().use { it.readBytes() }
}
