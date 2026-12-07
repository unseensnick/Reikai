package reikai.translate.page

import android.content.Context
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.data.download.DownloadProvider
import eu.kanade.tachiyomi.ui.reader.loader.DownloadPageLoader
import eu.kanade.tachiyomi.ui.reader.model.ReaderChapter
import reikai.novel.translate.QueuePlan
import reikai.novel.translate.TranslationCaller
import reikai.novel.translate.TranslationStatus
import reikai.novel.translate.TranslationTask
import tachiyomi.domain.chapter.repository.ChapterRepository
import tachiyomi.domain.manga.repository.MangaRepository
import tachiyomi.domain.source.service.SourceManager

/** A manga chapter in the background queue: its downloaded pages, translated by [MangaPageTranslator]. */
@Inject
@SingleIn(AppScope::class)
class MangaQueueSpecs(
    private val context: Context,
    private val mangas: MangaRepository,
    private val chapters: ChapterRepository,
    private val sources: SourceManager,
    private val downloadManager: DownloadManager,
    private val downloadProvider: DownloadProvider,
    private val translator: MangaPageTranslator,
) {

    suspend fun planFor(task: TranslationTask): QueuePlan {
        val chapter = chapters.getChapterById(task.chapterId) ?: return QueuePlan.Done
        val manga = mangas.getMangaById(chapter.mangaId)
        return when (val plan = translator.plan(manga, chapter)) {
            is MangaPageTranslator.Plan.Skip -> if (plan.status == DOWNLOADING) QueuePlan.Wait else QueuePlan.Done
            // Held, not dropped, while the page models are still on their way
            is MangaPageTranslator.Plan.Run -> if (!translator.modelsReady()) {
                QueuePlan.Wait
            } else {
                QueuePlan.Pages { caller -> translateDownloaded(plan, task.chapterId, caller) }
            }
        }
    }

    // Whether the chapter was done; false when it stopped short of its last page
    private suspend fun translateDownloaded(
        plan: MangaPageTranslator.Plan.Run,
        chapterId: Long,
        caller: TranslationCaller,
    ): Boolean {
        val chapter = chapters.getChapterById(chapterId) ?: return true
        val manga = mangas.getMangaById(chapter.mangaId)
        val source = sources.getOrStub(manga.source)
        // Only a downloaded chapter is translated in the background; one that is not is read in the reader
        if (!downloadManager.isChapterDownloaded(
                chapter.name,
                chapter.scanlator,
                chapter.url,
                manga.title,
                manga.source,
            )
        ) {
            return true
        }
        val loader =
            DownloadPageLoader(context, ReaderChapter(chapter), manga, source, downloadManager, downloadProvider)
        try {
            val pages = loader.getPages().map { page ->
                page.index to suspend {
                    loader.loadPage(page)
                    val stream = page.stream ?: error("A downloaded page has no image")
                    stream().use { it.readBytes() }
                }
            }
            translator.translate(plan, pages, caller) { _, _ -> }
        } finally {
            loader.recycle()
        }
        return caller.wanted()
    }

    private companion object {
        val DOWNLOADING = TranslationStatus.Original(TranslationStatus.Reason.DOWNLOADING)
    }
}
