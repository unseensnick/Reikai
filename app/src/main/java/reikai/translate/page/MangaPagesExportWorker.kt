package reikai.translate.page

import android.content.Context
import android.content.pm.ServiceInfo
import android.net.Uri
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.hippo.unifile.UniFile
import dev.zacsweers.metro.Inject
import eu.kanade.tachiyomi.data.notification.Notifications
import eu.kanade.tachiyomi.util.system.cancelNotification
import eu.kanade.tachiyomi.util.system.notificationBuilder
import eu.kanade.tachiyomi.util.system.notify
import eu.kanade.tachiyomi.util.system.setForegroundSafely
import eu.kanade.tachiyomi.util.system.workManager
import logcat.LogPriority
import mihon.app.di.AppGraph
import mihon.app.di.appGraph
import mihon.core.metro.metroGraph
import reikai.novel.export.EpubExportIds
import reikai.novel.export.EpubFileNames
import reikai.novel.export.writeBookNamed
import reikai.util.runCatchingCancellable
import tachiyomi.core.common.i18n.pluralStringResource
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.util.lang.launchIO
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.chapter.repository.ChapterRepository
import tachiyomi.domain.manga.repository.MangaRepository
import tachiyomi.i18n.MR
import mihon.icons.materialsymbols.R as MaterialSymbolsR

/**
 * Writes the chapters picked on a manga's details page into the folder the user picked, a CBZ each, every page its kept
 * translation or else its original ([TranslatedPagesExport]). Nothing is asked of an engine, so nothing is spent.
 * Foreground, since a long chapter takes a while; the notice names no series, so a hidden one stays hidden.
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

    private val exportIds = EpubExportIds(context, EpubExportIds.PAGES)

    private val progress by lazy {
        context.notificationBuilder(Notifications.CHANNEL_COMMON) {
            setSmallIcon(MaterialSymbolsR.drawable.rounded_book)
            setContentTitle(context.stringResource(MR.strings.translation_export_pages_running))
            setOngoing(true)
            setOnlyAlertOnce(true)
        }
    }

    override suspend fun getForegroundInfo(): ForegroundInfo = ForegroundInfo(
        Notifications.ID_PAGES_EXPORT_PROGRESS,
        progress.build(),
        ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
    )

    override suspend fun doWork(): Result {
        setForegroundSafely()
        try {
            val folder = inputData.getString(KEY_TARGET)?.let { UniFile.fromUri(context, Uri.parse(it)) }
                ?: return Result.failure()
            val ids = exportIds.read(id)
            val names = EpubFileNames(CBZ)
            var written = 0
            var translated = 0
            ids.forEachIndexed { at, chapterId ->
                progress.setProgress(ids.size, at, false)
                context.notify(Notifications.ID_PAGES_EXPORT_PROGRESS, progress.build())
                val chapter = chapters.getChapterById(chapterId) ?: return@forEachIndexed
                val manga = mangas.getMangaById(chapter.mangaId)
                val name = names.next("${manga.title} - ${chapter.name}")
                // Written beside under another name and renamed once whole, so a failure keeps a file already there
                runCatchingCancellable {
                    folder.writeBookNamed(context, name) { out ->
                        val done = export.write(manga, chapter, out) ?: error("Chapter $chapterId is not on the device")
                        translated += done.translated
                    }
                    written++
                }.onFailure { logcat(LogPriority.ERROR, it) { "Could not export chapter $chapterId" } }
            }
            context.notify(Notifications.ID_PAGES_EXPORT_RESULT, Notifications.CHANNEL_COMMON) {
                setSmallIcon(MaterialSymbolsR.drawable.rounded_book)
                setContentTitle(
                    context.pluralStringResource(MR.plurals.translation_export_pages_done, written, written),
                )
                setContentText(
                    context.pluralStringResource(
                        MR.plurals.translation_export_pages_translated,
                        translated,
                        translated,
                    ),
                )
                setAutoCancel(true)
            }
            return if (written > 0 || ids.isEmpty()) Result.success() else Result.failure()
        } finally {
            context.cancelNotification(Notifications.ID_PAGES_EXPORT_PROGRESS)
            exportIds.delete(id)
        }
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
                EpubExportIds(context, EpubExportIds.PAGES).write(request.id, chapterIds)
                context.workManager.enqueue(request)
            }
        }
    }
}
