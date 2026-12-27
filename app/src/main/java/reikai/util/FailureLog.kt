package reikai.util

import logcat.LogPriority
import tachiyomi.core.common.util.system.logcat

internal fun Any.logFailure(error: Throwable, what: () -> String) = logcat(LogPriority.ERROR) {
    "${what()}: ${error.failureDetails()}"
}
