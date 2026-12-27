package reikai.translate

import java.util.concurrent.atomic.AtomicLong

/**
 * When an answer was paid for and a chapter given Translate again, which are compared to tell an old answer from a new
 * one. Each time is later than every one before it, so two in one millisecond, or a phone's clock set back, never make
 * an old answer read as new or a paid one as old.
 */
class AnswerClock(private val wall: () -> Long = System::currentTimeMillis) {
    private val latest = AtomicLong()

    /** Every time handed out from here on is later than [at], as one read from a file or another device may be ahead. */
    fun saw(at: Long) {
        val _ = latest.accumulateAndGet(at, ::maxOf)
    }

    /** A time later than [known], what is stored of the other kind, and than every one seen or handed out. */
    fun after(known: Long): Long = latest.updateAndGet { maxOf(wall(), it + 1, known + 1) }
}
