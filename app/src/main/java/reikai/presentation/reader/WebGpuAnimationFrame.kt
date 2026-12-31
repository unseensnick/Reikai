package reikai.presentation.reader

import ca.mpreg.webgpuviewer.viewer.AnimationFrame
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext

/** A cancelled dispatch back to the player discards the result of withContext, including its native pixels. */
internal suspend fun <F : AutoCloseable> decodeAnimationFrame(
    dispatcher: CoroutineDispatcher,
    decode: () -> F?,
    wrap: (F) -> AnimationFrame,
): AnimationFrame? {
    var pending: F? = null
    try {
        withContext(dispatcher) { pending = decode() }
        val frame = pending ?: return null
        return wrap(frame).also { pending = null }
    } finally {
        pending?.close()
    }
}
