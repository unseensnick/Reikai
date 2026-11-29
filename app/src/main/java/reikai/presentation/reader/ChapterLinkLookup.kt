package reikai.presentation.reader

import kotlinx.coroutines.Deferred
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.milliseconds

internal suspend fun <T> Deferred<T?>.awaitChapterLink(): T? = try {
    withTimeoutOrNull(1_500.milliseconds) { await() }
} finally {
    cancel()
}
