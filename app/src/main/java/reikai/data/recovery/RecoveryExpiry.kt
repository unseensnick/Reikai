package reikai.data.recovery

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkerParameters
import eu.kanade.tachiyomi.util.system.workManager
import java.util.concurrent.TimeUnit

// WorkManager can wake a closed app. The durable deadline, not the work request's age, decides
// whether to discard a copy. A restarted app checks the same deadline before admitting workers.
class RecoveryExpiry(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result {
        val recovery = DatabaseRecovery.get(applicationContext)
        if (!recovery.expireIfDue()) return Result.retry()
        return if (recovery.expires != null) Result.retry() else Result.success()
    }
}

internal fun scheduleRecoveryExpiry(context: Context, recovery: DatabaseRecovery) {
    val deadline = recovery.expires ?: return
    val request = OneTimeWorkRequestBuilder<RecoveryExpiry>()
        .setInitialDelay((deadline - System.currentTimeMillis()).coerceAtLeast(0), TimeUnit.MILLISECONDS)
        .build()
    val _ = context.workManager.enqueueUniqueWork("database-recovery-expiry", ExistingWorkPolicy.REPLACE, request)
}
