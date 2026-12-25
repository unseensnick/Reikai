// Ported from Tsundoku (tsundoku d73638cd0, Apache-2.0), app/.../translation/TranslationJob.kt, with its end fixed:
// it runs the queue itself, so it ends only once no task is runnable and none is in progress.
package reikai.translate

import android.content.Context
import android.content.pm.ServiceInfo
import androidx.core.app.NotificationCompat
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
import reikai.data.work.stoppedAtTimeLimit
import reikai.presentation.translate.engineErrorResource
import reikai.translate.engine.TranslationResult.ErrorCode
import tachiyomi.core.common.Constants
import tachiyomi.core.common.i18n.pluralStringResource
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.i18n.MR

/** The background queue's foreground job; the system stopping it at its daily time limit pauses the queue. */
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
            queue.queued.collect { context.notify(Notifications.ID_TRANSLATION_PROGRESS, progress(it.size)) }
        }
        var ran = false
        try {
            setForegroundSafely()
            ran = true
            tasks.during(AppTask.TRANSLATION) {
                // Chapters translated since the run began, of those and the ones still queued, for the app-state banner
                val counted = launch {
                    combine(queue.doneInRun, queue.queued) { done, queued -> done to queued.size }
                        .collect { (done, left) -> tasks.report(AppTask.TRANSLATION, done, done + left) }
                }
                try {
                    queue.run(::stoppedAtTimeLimit)
                } finally {
                    counted.cancel()
                }
                // Asked once a run ends, never retried unasked on an engine that charges
                queue.lastRunEnd()?.let { context.notify(Notifications.ID_TRANSLATION_FAILED, ended(it)) }
            }
        } finally {
            updates.cancel()
            context.cancelNotification(Notifications.ID_TRANSLATION_PROGRESS)
            withContext(NonCancellable) { queue.onRunStopped(atTimeLimit = stoppedAtTimeLimit(), ran = ran) }
        }
        Result.success()
    }

    private fun ended(end: RunEnd) = context.notificationBuilder(Notifications.CHANNEL_COMMON) {
        setSmallIcon(android.R.drawable.stat_notify_error)
        setAutoCancel(true)
        setContentIntent(mainActivityPendingIntent(context, Constants.SHORTCUT_TRANSLATION_QUEUE))
        when (end) {
            is RunEnd.Failed -> {
                val count = end.count
                setContentTitle(context.pluralStringResource(MR.plurals.translation_queue_failed, count, count))
                if (end.canRetry) {
                    addAction(
                        0,
                        context.stringResource(MR.strings.action_retry),
                        NotificationReceiver.retryTranslationsPendingBroadcast(context),
                    )
                }
            }
            // No Retry: the queue stays paused through one, and is resumed where its chapters are listed
            is RunEnd.Paused -> {
                val why = context.whyPaused(end)
                setContentTitle(context.pausedTitle(end.left))
                setContentText(why)
                setStyle(NotificationCompat.BigTextStyle().bigText(why))
            }
        }
    }.build()

    private fun Context.pausedTitle(left: Int) = if (left > 0) {
        pluralStringResource(MR.plurals.translation_queue_paused, left, left)
    } else {
        stringResource(MR.strings.paused)
    }

    private fun Context.whyPaused(end: RunEnd.Paused) = if (end.isFull) {
        val storage = stringResource(engineErrorResource(ErrorCode.STORAGE_FAILED))
        stringResource(MR.strings.translation_queue_failed_because, storage)
    } else {
        stringResource(MR.strings.translation_queue_ran_away)
    }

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
