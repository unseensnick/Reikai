package reikai.util

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive

/**
 * Whether this ends the calling coroutine, so it has to be rethrown. A source's own `withTimeout` throws a
 * CancellationException as well, into a caller nobody cancelled: that is the source failing.
 */
suspend fun Throwable.endsCaller(): Boolean =
    this is CancellationException && (this !is TimeoutCancellationException || !currentCoroutineContext().isActive)
