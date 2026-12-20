package reikai.translate.page

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The phone's models, one holder at a time across every run, with reads put ahead of draws: a draw holds the phone
 * for minutes, and a read waiting behind it leaves its engine idle that long, where a read's step is seconds and sends
 * its requests out after it. A read is [due] from when it is asked until its first step, so a draw about to start
 * waits for it rather than racing it. A draw waits for reads only before it takes its heap, never while holding it.
 */
internal class PhoneLock {
    private val lock = Mutex()

    // Reads due to ask for the phone, until their first step ends
    private val ahead = MutableStateFlow(0)

    /** A read about to ask for the phone, ahead of draws until [Due.done]. */
    fun due(): Due {
        ahead.update { it + 1 }
        return Due()
    }

    inner class Due {
        private val ended = AtomicBoolean()

        fun done() {
            if (ended.compareAndSet(false, true)) ahead.update { it - 1 }
        }
    }

    /** [block] holding the phone for a read. */
    suspend fun <T> step(block: suspend () -> T): T = lock.withLock { block() }

    /**
     * [block] holding [bytes] of [shares] and the phone for a draw, which it may [Held.handOver] between models. It
     * waits for reads before it takes its heap, never while holding it: a read due waits on that heap before its step.
     */
    suspend fun <T> draw(shares: HeapShares, bytes: Long, block: suspend (Held) -> T): T {
        val _ = ahead.first { it == 0 }
        return shares.taking(bytes) {
            val held = Held()
            lock.lock(held)
            try {
                block(held)
            } finally {
                if (lock.holdsLock(held)) lock.unlock(held)
            }
        }
    }

    inner class Held {
        /** Lets whoever waits for the phone take it, with no model open, then takes it back in turn. */
        suspend fun handOver() {
            lock.unlock(this)
            lock.lock(this)
        }

        /** [block] with the phone let go, as while a request is out, then the phone taken back in turn. */
        suspend fun <T> away(block: suspend () -> T): T {
            lock.unlock(this)
            try {
                return block()
            } finally {
                lock.lock(this)
            }
        }
    }
}
