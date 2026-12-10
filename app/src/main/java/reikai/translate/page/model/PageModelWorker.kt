package reikai.translate.page.model

import android.app.PendingIntent
import android.content.Context
import android.content.pm.ServiceInfo
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkerParameters
import eu.kanade.tachiyomi.data.notification.Notifications
import eu.kanade.tachiyomi.util.system.cancelNotification
import eu.kanade.tachiyomi.util.system.notificationBuilder
import eu.kanade.tachiyomi.util.system.notify
import eu.kanade.tachiyomi.util.system.setForegroundSafely
import eu.kanade.tachiyomi.util.system.workManager
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import logcat.LogPriority
import mihon.app.di.AppGraph
import mihon.core.metro.metroGraph
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.util.system.logcat
import tachiyomi.i18n.MR
import mihon.icons.materialsymbols.R as MaterialSymbolsR

/** Fetches the page models with a progress notification; a dropped connection is retried, a bad file is not kept. */
class PageModelWorker(private val context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    private val models get() = context.metroGraph<AppGraph>().pageModels

    // WorkManager's own cancel intent for this run, so the notification's Cancel needs no receiver
    private val cancelIntent: PendingIntent by lazy { context.workManager.createCancelPendingIntent(id) }

    override suspend fun getForegroundInfo() = ForegroundInfo(
        Notifications.ID_PAGE_MODELS_PROGRESS,
        progress(percent = 0),
        ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
    )

    override suspend fun doWork(): Result {
        setForegroundSafely()
        var shown = -1
        try {
            val reader = context.metroGraph<AppGraph>().translationPlanning.global().manga.reader
            val whole = models.fetch(reader) { done, total ->
                // Once a percent, not once a read
                val percent = if (total > 0) (done * 100 / total).toInt() else 0
                if (percent != shown) {
                    shown = percent
                    context.notify(Notifications.ID_PAGE_MODELS_PROGRESS, progress(percent))
                }
            }
            if (whole) return Result.success()
            logcat(LogPriority.WARN) { "Page models incomplete after attempt ${runAttemptCount + 1}" }
            if (runAttemptCount + 1 < MAX_ATTEMPTS) return Result.retry()
            // Its own id: WorkManager takes the progress notification's down with the worker
            context.notify(Notifications.ID_PAGE_MODELS_FAILED, failed())
            return Result.failure()
        } finally {
            context.cancelNotification(Notifications.ID_PAGE_MODELS_PROGRESS)
        }
    }

    private fun progress(percent: Int) = context.notificationBuilder(Notifications.CHANNEL_COMMON) {
        setContentTitle(context.stringResource(MR.strings.page_models_downloading))
        setProgress(100, percent, false)
        setSmallIcon(android.R.drawable.stat_sys_download)
        setOngoing(true)
        setOnlyAlertOnce(true)
        addAction(
            MaterialSymbolsR.drawable.rounded_close,
            context.stringResource(MR.strings.action_cancel),
            cancelIntent,
        )
    }.build()

    private fun failed() = context.notificationBuilder(Notifications.CHANNEL_COMMON) {
        setContentTitle(context.stringResource(MR.strings.page_models_failed))
        setContentText(context.stringResource(MR.strings.page_models_failed_summary))
        setSmallIcon(android.R.drawable.stat_notify_error)
        setAutoCancel(true)
    }.build()

    companion object {
        private const val TAG = "PageModels"
        private const val MAX_ATTEMPTS = 3

        /** Starts the download, or leaves one already queued or running as it is. */
        fun start(context: Context, wifiOnly: Boolean) = enqueue(context, wifiOnly, ExistingWorkPolicy.KEEP)

        /**
         * A download queued behind any already running, since that one chose its files when it began and may lack a
         * set asked for since; it fetches only what is still missing when its turn comes.
         */
        fun startAfter(context: Context, wifiOnly: Boolean) =
            enqueue(context, wifiOnly, ExistingWorkPolicy.APPEND_OR_REPLACE)

        /** Cancels the download and waits for it to end, so it writes nothing after this returns. */
        suspend fun stop(context: Context) {
            context.workManager.cancelUniqueWork(TAG)
            context.workManager.getWorkInfosForUniqueWorkFlow(TAG).first { infos -> infos.all { it.state.isFinished } }
        }

        /** The download's runs by state, as WorkManager keeps them, finished ones until it prunes them. */
        fun runs(context: Context): Flow<List<WorkInfo.State>> =
            context.workManager.getWorkInfosForUniqueWorkFlow(TAG).map { infos -> infos.map { it.state } }

        /** A download still waiting for its network queued again under [wifiOnly]; one already running goes on. */
        suspend fun requeueIfWaiting(context: Context, wifiOnly: Boolean) {
            val infos = context.workManager.getWorkInfosForUniqueWorkFlow(TAG).first()
            val waiting = infos.any { it.state == WorkInfo.State.ENQUEUED }
            if (waiting) enqueue(context, wifiOnly, ExistingWorkPolicy.REPLACE)
        }

        private fun enqueue(context: Context, wifiOnly: Boolean, policy: ExistingWorkPolicy) {
            val network = NetworkRequest.Builder().apply {
                removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                if (wifiOnly) addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            }.build()
            // The request applies from Android 9; before it the type stands in, unmetered as near Wi-Fi as it gets
            val constraints = Constraints.Builder()
                .setRequiredNetworkRequest(network, if (wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED)
                .build()
            context.workManager.enqueueUniqueWork(
                TAG,
                policy,
                OneTimeWorkRequestBuilder<PageModelWorker>().setConstraints(constraints).addTag(TAG).build(),
            )
        }
    }
}
