package reikai.domain.track

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.ListenableWorker
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.OneTimeWorkRequestBuilder
import eu.kanade.domain.track.store.DelayedTrackingStore
import eu.kanade.tachiyomi.util.system.workManager
import kotlinx.coroutines.CancellationException
import logcat.LogPriority
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.core.common.util.system.logcat
import java.util.concurrent.TimeUnit

/**
 * One run of a delayed-tracking job: a queued id whose track is gone leaves the queue, the rest are
 * pushed, and the work retries while anything is left. A push that lands
 * takes its own item off the queue, so [push] never removes, and a row [trackOf] fails to read stays
 * queued. Both the manga and the novel job run this over their own queue file.
 */
suspend fun <T : Any> drainDelayedTracking(
    runAttemptCount: Int,
    queue: DelayedTrackingStore,
    trackOf: suspend (trackId: Long) -> T?,
    push: suspend (track: T) -> Unit,
): ListenableWorker.Result {
    if (runAttemptCount > 3) {
        return ListenableWorker.Result.failure()
    }

    withIOContext {
        queue.getItems().forEach { item ->
            val track = try {
                // Looked up again before it is dropped, as a title bound just now may have been given the row's id
                trackOf(item.trackId) ?: queue.settled {
                    trackOf(item.trackId).also { if (it == null) queue.remove(item.trackId) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Not the same as gone: dropping it here would lose progress that was never sent.
                logcat(LogPriority.ERROR, e) { "Could not read delayed track item: ${item.trackId}" }
                return@forEach
            }
            if (track == null) return@forEach
            logcat(LogPriority.DEBUG) {
                "Updating delayed track item: ${item.trackId}, last chapter read: ${item.lastChapterRead}"
            }
            push(track)
        }
    }

    return if (queue.getItems().isEmpty()) ListenableWorker.Result.success() else ListenableWorker.Result.retry()
}

/** The retry both delayed-tracking workers schedule: once online, backing off from five minutes. */
inline fun <reified W : ListenableWorker> delayedTrackingRequest(tag: String): OneTimeWorkRequest =
    OneTimeWorkRequestBuilder<W>()
        .setConstraints(Constraints(requiredNetworkType = NetworkType.CONNECTED))
        .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 5, TimeUnit.MINUTES)
        .addTag(tag)
        .build()

/** A new failure replaces the pending retry, so each queue has at most one, named by its [tag]. */
inline fun <reified W : ListenableWorker> enqueueDelayedTracking(
    context: Context,
    tag: String,
    policy: ExistingWorkPolicy = ExistingWorkPolicy.REPLACE,
) {
    context.workManager.enqueueUniqueWork(tag, policy, delayedTrackingRequest<W>(tag))
}

/**
 * Schedules the retry again where something waits in [queue] and none is scheduled: a job gives up after a few tries,
 * which waiting for the library to open uses up too, and only another failed push would have brought it back.
 */
inline fun <reified W : ListenableWorker> resumeDelayedTracking(
    context: Context,
    tag: String,
    queue: DelayedTrackingStore,
) {
    if (queue.getItems().isNotEmpty()) enqueueDelayedTracking<W>(context, tag, ExistingWorkPolicy.KEEP)
}
