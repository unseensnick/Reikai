package reikai.data.work

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.ListenableWorker
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import eu.kanade.tachiyomi.data.notification.Notifications
import eu.kanade.tachiyomi.util.system.notificationBuilder
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.i18n.MR

/** Some workers resolve repositories in their constructors, before doWork can defer them. */
internal class RecoveryWorkers(private val ready: () -> Boolean) : WorkerFactory() {
    override fun createWorker(
        appContext: Context,
        workerClassName: String,
        workerParameters: WorkerParameters,
    ): ListenableWorker? = if (ready()) {
        RenamedWorkers.createWorker(appContext, workerClassName, workerParameters)
    } else {
        RetryAfterRecovery(appContext, workerParameters)
    }

    private class RetryAfterRecovery(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
        override suspend fun doWork(): Result = Result.retry()

        // Expedited work on older Android versions needs a notification before even a retry can run.
        override suspend fun getForegroundInfo() = ForegroundInfo(
            Notifications.ID_RECOVERY_WAIT,
            applicationContext.notificationBuilder(Notifications.CHANNEL_COMMON) {
                setContentTitle(applicationContext.stringResource(MR.strings.app_migrating_title))
                setSmallIcon(android.R.drawable.stat_sys_download)
                setSilent(true)
            }.build(),
        )
    }
}
