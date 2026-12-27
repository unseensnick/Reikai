package reikai.util

import kotlinx.coroutines.flow.Flow
import logcat.LogPriority
import tachiyomi.core.common.util.system.logcat

/**
 * Collects this for as long as the app runs: one value [block] fails on is logged as [what] and passed over, where
 * [Flow.collect] would end, and every value after it would be missed.
 */
suspend fun <T> Flow<T>.collectEach(what: String, block: suspend (T) -> Unit) = collect { value ->
    runCatchingCancellable { block(value) }.onFailure { logcat(LogPriority.ERROR, it) { "Could not handle $what" } }
}
