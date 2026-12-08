// Ported from Tsundoku (tsundoku d73638cd0, Apache-2.0), app/.../translation/TranslationJob.kt, with its end fixed:
// it runs the queue itself, so it ends only once no task is runnable and none is in progress.
package reikai.novel.translate

import android.content.Context
import android.content.pm.ServiceInfo
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkerParameters
import eu.kanade.tachiyomi.data.notification.NotificationReceiver
import eu.kanade.tachiyomi.data.notification.Notifications
import eu.kanade.tachiyomi.util.system.cancelNotification
import eu.kanade.tachiyomi.util.system.notificationBuilder
import eu.kanade.tachiyomi.util.system.notify
import eu.kanade.tachiyomi.util.system.setForegroundSafely
import eu.kanade.tachiyomi.util.system.workManager
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import mihon.app.di.AppGraph
import mihon.core.metro.metroGraph
import reikai.data.notification.mainActivityPendingIntent
import reikai.data.task.AppTask
import reikai.data.work.runIsOver
import tachiyomi.core.common.Constants
import tachiyomi.core.common.i18n.pluralStringResource
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.i18n.MR

/** The background queue's foreground job; the system stopping it (its daily time limit) pauses the queue. */
class TranslationJob(private val context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    private val queue get() = context.metroGraph<AppGraph>().translationQueue
    private val tasks get() = context.metroGraph<AppGraph>().appTaskProgress

    override suspend fun getForegroundInfo() = ForegroundInfo(
        Notifications.ID_TRANSLATION_PROGRESS,
        progress(left = 0),
        ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
    )

    override suspend fun doWork(): Result = coroutineScope {
        val updates = launch {
            combine(queue.queued, queue.running) { queued, _ -> queued.size }
                .collect { context.notify(Notifications.ID_TRANSLATION_PROGRESS, progress(it)) }
        }
        var ran = false
        try {
            setForegroundSafely()
            ran = true
            tasks.during(AppTask.TRANSLATION) {
                // Chapters done since the run began, of those and the ones still queued, for the app-state banner
                val counted = launch {
                    var done = 0
                    var before = emptySet<ChapterKey>()
                    combine(queue.queued, queue.failed) { now, failed ->
                        now to failed.mapTo(HashSet()) { it.key }
                    }.collect { (now, failed) ->
                        val keys = now.mapTo(HashSet()) { it.key }
                        // A chapter that failed left the queue without being done
                        done += (before - keys - failed).size
                        before = keys
                        tasks.report(AppTask.TRANSLATION, done, done + keys.size)
                    }
                }
                try {
                    queue.run()
                } finally {
                    counted.cancel()
                }
                // Asked once a run ends, never retried unasked on an engine that charges
                val failedNow = queue.failedInLastRun()
                if (failedNow > 0) context.notify(Notifications.ID_TRANSLATION_FAILED, failed(failedNow))
            }
        } finally {
            updates.cancel()
            context.cancelNotification(Notifications.ID_TRANSLATION_PROGRESS)
            // Stopped by the system rather than finished or cancelled by the app: paused, so it holds no service
            withContext(NonCancellable) { queue.onRunStopped(atTimeLimit = !runIsOver(), ran = ran) }
        }
        Result.success()
    }

    private fun failed(count: Int) = context.notificationBuilder(Notifications.CHANNEL_COMMON) {
        setContentTitle(context.pluralStringResource(MR.plurals.translation_queue_failed, count, count))
        setSmallIcon(android.R.drawable.stat_notify_error)
        setAutoCancel(true)
        setContentIntent(mainActivityPendingIntent(context, Constants.SHORTCUT_TRANSLATION_QUEUE))
        addAction(
            0,
            context.stringResource(MR.strings.action_retry),
            NotificationReceiver.retryTranslationsPendingBroadcast(context),
        )
    }.build()

    private fun progress(left: Int) = context.notificationBuilder(Notifications.CHANNEL_COMMON) {
        setContentTitle(context.stringResource(MR.strings.translation_queue_running))
        if (left > 0) setContentText(context.pluralStringResource(MR.plurals.translation_queue_left, left, left))
        setSmallIcon(android.R.drawable.stat_sys_download)
        setOngoing(true)
        setOnlyAlertOnce(true)
    }.build()

    companion object {
        private const val TAG = "TranslationJob"

        fun start(context: Context) {
            context.workManager.enqueueUniqueWork(
                TAG,
                // Behind a run that is ending, which the queue no longer counts on to take this task
                ExistingWorkPolicy.APPEND_OR_REPLACE,
                OneTimeWorkRequestBuilder<TranslationJob>().addTag(TAG).build(),
            )
        }
    }
}
