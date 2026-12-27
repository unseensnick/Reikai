package reikai.util

import logcat.LogPriority
import tachiyomi.core.common.util.system.logcat

// Crash logs include logcat. An extension or HTTP client can quote a chapter address or key in any cause's message.
internal fun Any.logFailure(error: Throwable, what: () -> String) = logcat(LogPriority.ERROR) {
    // Put the original throw site ahead of a potentially long wrapper stack. Causes can be cyclic.
    val kinds = generateSequence(error) { it.cause }.take(MAX_CAUSES).joinToString(" from ") { cause ->
        val origin = if (cause === error) null else cause.stackTrace.firstOrNull()
        cause.javaClass.name + (origin?.let { " at $it" } ?: "")
    }
    "${what()} ($kinds)" + error.stackTrace.joinToString("") { "\n\tat $it" }
}

private const val MAX_CAUSES = 5
