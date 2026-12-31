package reikai.util

import eu.kanade.tachiyomi.network.HttpException

/**
 * This failure's stack trace without any exception's message, for a log a user may share. What was being
 * read reaches those messages: an extension, a plugin or OkHttp quotes the address it asked, or a key.
 */
fun Throwable.failureDetails(): String =
    // A cause chain can be cyclic.
    generateSequence(this) { it.cause }.take(MAX_CAUSES).joinToString("\nCaused by: ") { cause ->
        val status = if (cause is HttpException) " HTTP ${cause.code}" else ""
        cause.javaClass.name + status + cause.stackTrace.joinToString("") { "\n\tat $it" }
    }

private const val MAX_CAUSES = 5
