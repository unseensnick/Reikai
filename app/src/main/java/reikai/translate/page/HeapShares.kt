package reikai.translate.page

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * The heap the page work may hold, shared out in bytes across every run: a draw takes what it is sized at, and a read
 * what its page holds while it waits on a model, so reads let off the phone never crowd a draw out of memory. A share
 * is always taken before the phone, so a holder of the phone never waits on one. Waiters go in turn, so a draw is not
 * passed by a stream of reads, and a share larger than the [budget] waits for the rest to end and then runs alone.
 */
internal class HeapShares(private val budget: Long) {
    private val turn = Mutex()
    private val taken = MutableStateFlow(0L)

    suspend fun <T> taking(bytes: Long, block: suspend () -> T): T {
        // A budget no larger than nothing bounds nothing, as a heap no larger than the app's own leaves pages whole
        val share = bytes.coerceIn(0L, budget.coerceAtLeast(0L))
        turn.withLock {
            val _ = taken.first { it + share <= budget.coerceAtLeast(0L) }
            taken.update { it + share }
        }
        try {
            return block()
        } finally {
            taken.update { it - share }
        }
    }
}
