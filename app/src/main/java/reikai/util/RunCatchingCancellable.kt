package reikai.util

import kotlinx.coroutines.CancellationException

/** [runCatching] that rethrows [CancellationException], so a cancelled coroutine dies instead of
 *  reporting the cancelled call as an ordinary failure and carrying on. A source's own timeout is
 *  such a failure ([endsCaller]). */
internal suspend inline fun <T> runCatchingCancellable(block: () -> T): Result<T> = try {
    Result.success(block())
} catch (e: Throwable) {
    if (e.endsCaller()) throw e
    Result.failure(e)
}
