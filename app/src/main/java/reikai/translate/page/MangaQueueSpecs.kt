package reikai.translate.page

import android.content.Context
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.data.download.DownloadProvider
import eu.kanade.tachiyomi.ui.reader.loader.DownloadPageLoader
import eu.kanade.tachiyomi.ui.reader.model.ReaderChapter
import reikai.data.local.pageLoader
import reikai.novel.translate.PagesOutcome
import reikai.novel.translate.QueuePlan
import reikai.novel.translate.TranslationCaller
import reikai.novel.translate.TranslationStatus
import reikai.novel.translate.TranslationTask
import reikai.novel.translate.engine.TranslationEngines
import tachiyomi.domain.chapter.repository.ChapterRepository
import tachiyomi.domain.manga.repository.MangaRepository
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.source.local.LocalSource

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
    private val engines: TranslationEngines,
) {

    suspend fun planFor(task: TranslationTask): QueuePlan {
        // Held while an engine charges for a chapter nobody asked for, so a free engine again resumes it
        if (!task.asked && engines.mangaPagesCharge()) return QueuePlan.Wait
        val chapter = chapters.getChapterById(task.chapterId) ?: return QueuePlan.Done
        val manga = mangas.getMangaById(chapter.mangaId)
        return when (val plan = translator.plan(manga, chapter)) {
            is MangaPageTranslator.Plan.Skip -> if (plan.status == DOWNLOADING) QueuePlan.Wait else QueuePlan.Done
            // Held, not dropped, while the page models are still on their way
            is MangaPageTranslator.Plan.Run -> if (!translator.modelsReady()) {
                QueuePlan.Wait
            } else {
                QueuePlan.Pages { caller -> translateDownloaded(plan, task, caller) }
            }
        }
    }

    /** Whether translating a manga chapter's pages now would be charged for. */
    fun charges(): Boolean = engines.mangaPagesCharge()

    private suspend fun translateDownloaded(
        plan: MangaPageTranslator.Plan.Run,
        task: TranslationTask,
        caller: TranslationCaller,
    ): PagesOutcome {
        val session = translator.session()
        val chapter = chapters.getChapterById(task.chapterId) ?: return PagesOutcome.Done
        val manga = mangas.getMangaById(chapter.mangaId)
        val source = sources.getOrStub(manga.source)
        // Only a chapter on the device is translated in the background, downloaded or local; one online is read in
        // the reader
        val downloaded = downloadManager.isChapterDownloaded(
            chapter.name,
            chapter.scanlator,
            chapter.url,
            manga.title,
            manga.source,
        )
        val loader = when {
            downloaded ->
                DownloadPageLoader(context, ReaderChapter(chapter), manga, source, downloadManager, downloadProvider)
            source is LocalSource -> source.pageLoader(context, chapter)
            else -> return PagesOutcome.Done
        }
        try {
            val pages = loader.getPages().map { page ->
                page.index to suspend {
                    loader.loadPage(page)
                    val stream = page.stream ?: error("A downloaded page has no image")
                    stream().use { it.readBytes() }
                }
            }
            // Each page kept, done now or before; one the engine did not answer is not
            var kept = 0
            val error = translator.translate(plan, pages, caller) { _, _ -> kept++ }
            if (!caller.wanted()) return PagesOutcome.Stopped
            // A page the engine left unanswered is not kept, so the chapter is not whole
            if (kept < pages.size) return PagesOutcome.Failed(error)
            if (pages.isNotEmpty()) translator.finished(plan, session, caller, task.asked)
        } finally {
            loader.recycle()
        }
        return PagesOutcome.Done
    }

    private companion object {
        val DOWNLOADING = TranslationStatus.Original(TranslationStatus.Reason.DOWNLOADING)
    }
}
