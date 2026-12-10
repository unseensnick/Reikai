package reikai.translate.mlkit

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * One open handle per key, shared by every caller. A handle is closed only once nobody uses it: after [idleMillis]
 * with no use, or at once when [drop]ped, or, dropped while in use, as its last user lets go. A use cancelled or
 * failed lets go too, so nothing it opened stays open for the process.
 */
internal class SharedHandles<K, T>(
    private val scope: CoroutineScope,
    private val idleMillis: Long,
    private val open: (K) -> T,
    private val close: (T) -> Unit,
) {
    private inner class Held(val handle: T) {
        var users = 0
        var closing: Job? = null
    }

    private val held = mutableMapOf<K, Held>()

    suspend fun <R> using(key: K, block: suspend (T) -> R): R {
        val taken = synchronized(held) {
            held.getOrPut(key) { Held(open(key)) }.also {
                it.users++
                it.closing?.cancel()
            }
        }
        try {
            return block(taken.handle)
        } finally {
            release(key, taken)
        }
    }

    /** Closes the handles whose key [matches], each once nobody uses it. */
    fun drop(matches: (K) -> Boolean) = synchronized(held) {
        held.keys.filter(matches).forEach { key ->
            val gone = held.getValue(key)
            held.remove(key)
            gone.closing?.cancel()
            if (gone.users == 0) close(gone.handle)
        }
    }

    private fun release(key: K, taken: Held) {
        synchronized(held) {
            if (--taken.users > 0) return
            if (held[key] !== taken) {
                close(taken.handle)
                return
            }
            taken.closing = scope.launch {
                delay(idleMillis)
                // Checked again under the lock: a caller can take the handle between the wait and here
                synchronized(held) {
                    if (held[key] === taken && taken.users == 0) {
                        held.remove(key)
                        close(taken.handle)
                    }
                }
            }
        }
    }
}
