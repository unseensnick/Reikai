package reikai.util

import eu.kanade.tachiyomi.network.HttpException

// A plugin or HTTP client may include the requested address or a key in any exception message.
fun Throwable.failureDetails(): String {
    // Keep nested throw sites before the outer stack. A cause chain can be cyclic.
    val kinds = generateSequence(this) { it.cause }.take(MAX_CAUSES).joinToString(" from ") { cause ->
        val status = if (cause is HttpException) " HTTP ${cause.code}" else ""
        val origin = if (cause === this) null else cause.stackTrace.firstOrNull()
        cause.javaClass.name + status + (origin?.let { " at $it" } ?: "")
    }
    return "($kinds)" + stackTrace.joinToString("") { "\n\tat $it" }
}

private const val MAX_CAUSES = 5
