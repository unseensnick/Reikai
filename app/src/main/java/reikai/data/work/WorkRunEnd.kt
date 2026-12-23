package reikai.data.work

import android.annotation.SuppressLint
import androidx.work.ListenableWorker
import androidx.work.WorkInfo
import androidx.work.WorkInfo.Companion.STOP_REASON_FOREGROUND_SERVICE_TIMEOUT

/**
 * Whether a run that ended, [stopped] or not, is done with the files it was started on: WorkManager runs one
 * the system stopped again from the same input, so only a run that finished or the app cancelled is.
 */
fun runIsOver(stopped: Boolean, stopReason: Int): Boolean =
    !stopped || stopReason == WorkInfo.STOP_REASON_CANCELLED_BY_APP

// getStopReason is a plain read in WorkManager 2.12, and an app cancel records CANCELLED_BY_APP on every API
// (CancelWorkRunnable); @RequiresApi(31) is about the system's own reasons, which this only tells apart.
@SuppressLint("NewApi")
fun ListenableWorker.runIsOver(): Boolean = runIsOver(isStopped, stopReason)

/**
 * Whether the system stopped a run at the daily time limit it gives a foreground service, past which a rerun could
 * start none. WorkManager names that reason itself on every Android version, where any other stop may come unnamed.
 */
fun stoppedAtTimeLimit(stopped: Boolean, stopReason: Int): Boolean =
    stopped && stopReason == STOP_REASON_FOREGROUND_SERVICE_TIMEOUT

@SuppressLint("NewApi")
fun ListenableWorker.stoppedAtTimeLimit(): Boolean = stoppedAtTimeLimit(isStopped, stopReason)
