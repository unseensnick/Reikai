package reikai.translate.page

import android.content.Context
import android.content.pm.ServiceInfo
import android.net.Uri
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkerParameters
import androidx.work.await
import androidx.work.workDataOf
import com.hippo.unifile.UniFile
import dev.zacsweers.metro.Inject
import eu.kanade.tachiyomi.util.system.notify
import eu.kanade.tachiyomi.util.system.workManager
import logcat.LogPriority
import mihon.app.di.AppGraph
import mihon.app.di.appGraph
import mihon.core.metro.metroGraph
import reikai.data.export.ExportWork
import reikai.novel.export.EpubTextMode
import reikai.novel.export.writeBookNamed
import reikai.translate.ExportRun
import reikai.util.runCatchingCancellable
import tachiyomi.core.common.i18n.pluralStringResource
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.util.lang.launchIO
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.chapter.repository.ChapterRepository
import tachiyomi.domain.manga.repository.MangaRepository
import tachiyomi.i18n.MR

/**
 * Writes the chapters picked on a manga's details page into the folder the user picked, a CBZ each, every page as the
 * reader shows it translated or else its original ([TranslatedPagesExport]). Nothing is asked of an engine, so nothing
 * is spent. Foreground, since a long chapter takes a while; the notice names no series, so a hidden one stays hidden.
 */
class MangaPagesExportWorker(
    private val context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params) {

    private val graph: AppGraph = context.metroGraph()

    init {
        graph.inject(this)
    }

    @Inject private lateinit var mangas: MangaRepository

    @Inject private lateinit var chapters: ChapterRepository

    @Inject private lateinit var export: TranslatedPagesExport

    private val progress by lazy {
        ExportWork.PAGES.progress(context, id)
            .setContentTitle(context.stringResource(MR.strings.translation_export_pages_running))
    }

    override suspend fun getForegroundInfo(): ForegroundInfo = ForegroundInfo(
        ExportWork.PAGES.progressId,
        progress.build(),
        ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
    )

    override suspend fun doWork(): Result = ExportWork.PAGES.run(context, this, ::exportAll)

    private suspend fun exportAll(ids: List<Long>): Result {
        val folder = inputData.getString(KEY_TARGET)?.let { UniFile.fromUri(context, Uri.parse(it)) }
            ?: return Result.failure()
        val books = ExportRun(context.stringResource(MR.strings.export_epub_text_translated), CBZ)
        var written = 0
        var failed = 0
        var translated = 0
        ids.forEachIndexed { at, chapterId ->
            progress.setProgress(ids.size, at, false)
            context.notify(ExportWork.PAGES.progressId, progress.build())
            val chapter = chapters.getChapterById(chapterId) ?: return@forEachIndexed
            val manga = mangas.getMangaById(chapter.mangaId)
            // Named by what was asked, as a translated EPUB is, whatever share of its pages came out translated
            val name = books.fileName("${manga.title} - ${chapter.name}", EpubTextMode.TRANSLATED)
            // Written beside under another name and renamed once whole, so a failure keeps a file already there
            runCatchingCancellable {
                var done: TranslatedPagesExport.Written? = null
                folder.writeBookNamed(context, name) { out ->
                    done = export.write(manga, chapter, out) { !isStopped }
                        ?: error("Chapter $chapterId is not on the device")
                }
                done?.let {
                    translated += it.translated
                    books.written(it.leftOriginal, it.partly)
                }
                written++
            }.onFailure {
                failed++
                logcat(LogPriority.ERROR, it) { "Could not export chapter $chapterId" }
            }
        }
        ExportWork.PAGES.notifyResult(
            context,
            context.pluralStringResource(MR.plurals.translation_export_pages_done, written, written),
            context.pluralStringResource(MR.plurals.translation_export_pages_translated, translated, translated),
            ExportWork.untranslatedLine(context, books),
            failed.takeIf { it > 0 }
                ?.let { context.pluralStringResource(MR.plurals.translation_export_pages_failed, it, it) },
        )
        return if (written > 0 || ids.isEmpty()) Result.success() else Result.failure()
    }

    companion object {
        private const val KEY_TARGET = "target"
        private const val CBZ = ".cbz"

        /** Writes [chapterIds], each downloaded, into the folder [tree] as CBZ files; the ids go in a file, past 10 KB. */
        fun start(context: Context, chapterIds: List<Long>, tree: Uri) {
            val request = OneTimeWorkRequestBuilder<MangaPagesExportWorker>()
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .setInputData(workDataOf(KEY_TARGET to tree.toString()))
                .build()
            context.appGraph.appCoroutineScope.launchIO {
                val queued = ExportWork.PAGES.queue(context, request.id, chapterIds) {
                    context.workManager.enqueue(request).await()
                }
                if (!queued) {
                    ExportWork.PAGES.notifyResult(
                        context,
                        context.pluralStringResource(
                            MR.plurals.translation_export_pages_failed,
                            chapterIds.size,
                            chapterIds.size,
                        ),
                    )
                }
            }
        }
    }
}
