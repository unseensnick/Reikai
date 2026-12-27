package reikai.domain.translate

import java.util.concurrent.atomic.AtomicLong

/**
 * Times stored to be compared with others stored, each later than every one before it, so two in one millisecond, or a
 * phone's clock set back, never swap what came first. One for each kind of time: when an answer was paid for beside
 * when a chapter was given Translate again, and apart from those, when a cache row was last used.
 */
class RisingClock(private val wall: () -> Long = System::currentTimeMillis) {
    private val latest = AtomicLong()

    /** Every time handed out from here on is later than [at], as one read from a file or another device may be ahead. */
    fun saw(at: Long) {
        val _ = latest.accumulateAndGet(at, ::maxOf)
    }

    /** A time later than [known], what is stored of the other kind, and than every one seen or handed out. */
    fun after(known: Long): Long = latest.updateAndGet { maxOf(wall(), it + 1, known + 1) }
}
