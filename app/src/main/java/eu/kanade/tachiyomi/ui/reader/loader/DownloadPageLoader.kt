package eu.kanade.tachiyomi.ui.reader.loader

import android.content.Context
import android.net.Uri
import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.data.download.DownloadProvider
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.ui.reader.model.ReaderChapter
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import mihon.core.archive.archiveReader
import tachiyomi.domain.manga.model.Manga

/**
 * Loader used to load a chapter from the downloaded chapters.
 */
internal class DownloadPageLoader(
    private val context: Context,
    private val chapter: ReaderChapter,
    private val manga: Manga,
    private val source: Source,
    private val downloadManager: DownloadManager,
    private val downloadProvider: DownloadProvider,
) : PageLoader() {

    private var archivePageLoader: ArchivePageLoader? = null

    override var isLocal: Boolean = true

    // RK --> recheck when the file is opened, and never fall through to another release's folder
    override suspend fun getPages(): List<ReaderPage> = downloadManager.withReaderFiles(manga) {
        val access = downloadManager.readerAccess(manga, chapter)
        val dbChapter = chapter.chapter
        check(access.readable(dbChapter.id))
        val chapterPath = access.copies[dbChapter.id] ?: checkNotNull(
            downloadProvider.findChapterDir(dbChapter.name, dbChapter.scanlator, dbChapter.url, manga.title, source),
        )
        if (chapterPath.isFile) getPagesFromArchive(chapterPath) else getPagesFromDirectory(chapterPath)
    }
    // RK <--

    override fun recycle() {
        super.recycle()
        archivePageLoader?.recycle()
    }

    private suspend fun getPagesFromArchive(file: UniFile): List<ReaderPage> {
        val loader = ArchivePageLoader(file.archiveReader(context)).also { archivePageLoader = it }
        return loader.getPages()
    }

    // RK --> use the folder verified above
    private suspend fun getPagesFromDirectory(folder: UniFile): List<ReaderPage> {
        val pages = downloadManager.buildPageList(folder)
        // RK <--
        return pages.map { page ->
            ReaderPage(page.index, page.url, page.imageUrl) {
                context.contentResolver.openInputStream(page.uri ?: Uri.EMPTY)!!
            }.apply {
                status = Page.State.Ready
            }
        }
    }

    override suspend fun loadPage(page: ReaderPage) {
        archivePageLoader?.loadPage(page)
    }
}
