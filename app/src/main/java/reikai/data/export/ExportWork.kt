package reikai.data.export

import android.content.Context
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.ListenableWorker
import eu.kanade.tachiyomi.data.notification.Notifications
import eu.kanade.tachiyomi.util.system.cancelNotification
import eu.kanade.tachiyomi.util.system.notificationBuilder
import eu.kanade.tachiyomi.util.system.notify
import eu.kanade.tachiyomi.util.system.setForegroundSafely
import eu.kanade.tachiyomi.util.system.workManager
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import logcat.LogPriority
import mihon.core.migration.Migrator
import reikai.data.recovery.DatabaseRecovery
import reikai.data.work.runIsOver
import reikai.translate.ExportRun
import reikai.util.runCatchingCancellable
import tachiyomi.core.common.i18n.pluralStringResource
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.util.system.logcat
import tachiyomi.i18n.MR
import java.util.UUID
import mihon.icons.materialsymbols.R as MaterialSymbolsR

/**
 * How every export runs, a novel's EPUB and a manga chapter's CBZ alike: its ids saved for its work and pruned of
 * finished ones ([ExportIds]), one run at a time per kind, a progress notice with Cancel, one finished notice. Each kind
 * is told apart by its [worker] class, which WorkManager tags every request with, queued before this or after.
 */
enum class ExportWork(
    private val folder: String,
    private val worker: Class<out ListenableWorker>,
    val progressId: Int,
    private val resultId: Int,
) {
    EPUB(
        "epub-export",
        reikai.novel.export.NovelEpubExportWorker::class.java,
        Notifications.ID_EPUB_EXPORT_PROGRESS,
        Notifications.ID_EPUB_EXPORT_RESULT,
    ),
    PAGES(
        "pages-export",
        reikai.translate.page.MangaPagesExportWorker::class.java,
        Notifications.ID_PAGES_EXPORT_PROGRESS,
        Notifications.ID_PAGES_EXPORT_RESULT,
    ),
    ;

    // One run at a time, each its own work: a WorkManager chain would cancel or fail every export queued behind one the
    // user cancelled or that failed, and the progress notice holds one run
    private val running = Mutex()
    private val queueing = Mutex()

    fun ids(context: Context) = ExportIds(context, DatabaseRecovery.queueStore(folder))

    /**
     * Saves [ids] for [work] and enqueues it, locked with the enqueue awaited, so the next export's prune sees this one
     * unfinished and keeps its ids. False, with nothing queued, when the ids cannot be saved.
     */
    suspend fun queue(context: Context, work: UUID, ids: List<Long>, enqueue: suspend () -> Unit): Boolean =
        queue(ids(context), work, ids, { unfinished(context) }, enqueue)

    internal suspend fun queue(
        store: ExportIds,
        work: UUID,
        ids: List<Long>,
        unfinished: suspend () -> Set<UUID>,
        enqueue: suspend () -> Unit,
    ): Boolean = queueing.withLock {
        val unfinishedWork = unfinished()
        val _ = runCatchingCancellable {
            store.prune(unfinishedWork)
            store.write(work, ids)
        }
            .onFailure { logcat(LogPriority.ERROR, it) { "Could not save an export's ids" } }
            .getOrNull() ?: return@withLock false
        enqueue()
        true
    }

    private suspend fun unfinished(context: Context): Set<UUID> =
        context.workManager.getWorkInfosByTagFlow(worker.name).first()
            .filterNot { it.state.isFinished }
            .mapTo(HashSet()) { it.id }

    /**
     * [export] run for [worker] over its saved ids, foreground; a run whose ids are gone fails rather than report
     * nothing exported as done. The ids stay for WorkManager's rerun of a run the system stopped.
     */
    suspend fun run(
        context: Context,
        worker: CoroutineWorker,
        export: suspend (List<Long>) -> ListenableWorker.Result,
    ): ListenableWorker.Result {
        val _ = Migrator.await()
        return running.withLock {
            worker.setForegroundSafely()
            // WorkManager clears the progress only with a foreground service it started; a refused start leaves it
            try {
                ids(context).exporting(worker.id, { worker.runIsOver() }) { ids ->
                    ids?.let { export(it) } ?: ListenableWorker.Result.failure()
                }
            } finally {
                context.cancelNotification(progressId)
            }
        }
    }

    /** The ongoing notice of [work], with WorkManager's own cancel intent, so the action needs no receiver. */
    fun progress(context: Context, work: UUID): NotificationCompat.Builder =
        context.notificationBuilder(Notifications.CHANNEL_COMMON) {
            setSmallIcon(MaterialSymbolsR.drawable.rounded_book)
            setOngoing(true)
            setOnlyAlertOnce(true)
            addAction(
                MaterialSymbolsR.drawable.rounded_close,
                context.stringResource(MR.strings.action_cancel),
                context.workManager.createCancelPendingIntent(work),
            )
        }

    /** The finished notice: [title], then each of [lines] that has something to say. */
    fun notifyResult(context: Context, title: String, vararg lines: String?) {
        val text = lines.filterNotNull().joinToString("\n").takeIf { it.isNotEmpty() }
        context.notify(resultId, Notifications.CHANNEL_COMMON) {
            setSmallIcon(MaterialSymbolsR.drawable.rounded_book)
            setContentTitle(title)
            if (text != null) {
                setContentText(text)
                setStyle(NotificationCompat.BigTextStyle().bigText(text))
            }
            setAutoCancel(true)
        }
    }

    companion object {
        /** What the finished notice says of [run]'s chapters not translated whole, null when each was. */
        fun untranslatedLine(context: Context, run: ExportRun): String? = listOf(
            run.leftOriginal to MR.plurals.export_epub_untranslated,
            run.partly to MR.plurals.export_partly_translated,
        ).filter { (count, _) -> count > 0 }
            .joinToString("\n") { (count, line) -> context.pluralStringResource(line, count, count) }
            .ifEmpty { null }
    }
}
