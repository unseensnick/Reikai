package reikai.translate.page.model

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
import kotlinx.coroutines.flow.first
import logcat.LogPriority
import mihon.app.di.AppGraph
import mihon.core.metro.metroGraph
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.util.system.logcat
import tachiyomi.i18n.MR

/** Fetches the page models with a progress notification; a dropped connection is retried, a bad file is not kept. */
class PageModelWorker(private val context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    private val models get() = context.metroGraph<AppGraph>().pageModels

    override suspend fun getForegroundInfo() = ForegroundInfo(
        Notifications.ID_PAGE_MODELS_PROGRESS,
        progress(percent = 0),
        ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
    )

    override suspend fun doWork(): Result {
        setForegroundSafely()
        var shown = -1
        try {
            val whole = models.fetch { done, total ->
                // Once a percent, not once a read
                val percent = if (total > 0) (done * 100 / total).toInt() else 0
                if (percent != shown) {
                    shown = percent
                    context.notify(Notifications.ID_PAGE_MODELS_PROGRESS, progress(percent))
                }
            }
            if (whole) return Result.success()
            logcat(LogPriority.WARN) { "Page models incomplete after attempt ${runAttemptCount + 1}" }
            return if (runAttemptCount + 1 < MAX_ATTEMPTS) Result.retry() else Result.failure()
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
    }.build()

    companion object {
        private const val TAG = "PageModels"
        private const val MAX_ATTEMPTS = 3

        /** Starts the download, or leaves one already queued or running as it is. */
        fun start(context: Context, wifiOnly: Boolean) = enqueue(context, wifiOnly, ExistingWorkPolicy.KEEP)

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
