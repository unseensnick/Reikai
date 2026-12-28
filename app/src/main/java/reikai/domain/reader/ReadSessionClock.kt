package reikai.domain.reader

import reikai.domain.readinglog.ReadingActivity
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant

/**
 * When the chapter on screen began being read, for its history's time read, in both readers. [take]
 * reads and stops the clock in one step, so two history saves that overlap count a session once
 * (mihon 553762fae clears the start before its save awaits; one locked step leaves no window at all).
 * A [hold] (the reader's menu open) banks the time so far and counts nothing until it is released.
 */
class ReadSessionClock(private val activity: ReadingActivity) {

    private var period = activity.current

    private var isActive = false
    private var runningSince: Instant? = null
    private var bankedMs = 0L
    private var isHeld = false

    @Synchronized
    fun start(now: Instant) {
        period = activity.current
        isActive = true
        bankedMs = 0L
        runningSince = if (isHeld) null else now
    }

    /** Starts a session unless one is running, which a reader coming back to the screen keeps: read aloud played on. */
    @Synchronized
    fun resume(now: Instant) {
        if (!isActive) start(now)
    }

    /** While [held], the session counts nothing; releasing it runs the session on, if one is open. */
    @Synchronized
    fun hold(held: Boolean, now: Instant) {
        if (held == isHeld) return
        forgetClearedTime(now, activity.current)
        isHeld = held
        if (held) {
            runningSince?.let { bankedMs += (now - it).inWholeMilliseconds }
            runningSince = null
        } else if (isActive) {
            runningSince = now
        }
    }

    // A held reader may have banked time long before a clear. Keep only the part of an interval
    // that was actually running afterwards, without restarting a stopped or held clock.
    private fun forgetClearedTime(now: Instant, current: ReadingActivity.Period) {
        if (period === current) return
        period = current
        bankedMs = 0L
        runningSince = runningSince?.let { now - current.remaining((now - it).inWholeMilliseconds).milliseconds }
    }

    /** The session's length up to [now], or 0 when none is running; the clock is stopped after. */
    @Synchronized
    fun take(now: Instant, requested: ReadingActivity.Period): Long {
        // An old save can resume after an owner lookup. It must not stop a newer session.
        if (requested !== activity.current) return 0L
        forgetClearedTime(now, requested)
        val total = bankedMs + (runningSince?.let { (now - it).inWholeMilliseconds } ?: 0L)
        isActive = false
        runningSince = null
        bankedMs = 0L
        return total
    }
}
