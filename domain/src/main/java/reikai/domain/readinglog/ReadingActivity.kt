package reikai.domain.readinglog

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.ComparableTimeMark
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * One per history repository. Capture [current] before dispatching work or suspending to look up the
 * owner. A clear either waits for the complete write or retires its period before it can start.
 * Nothing needs to survive a restart since the queued work cannot survive one either.
 */
class ReadingActivity(private val time: TimeSource.WithComparableMarks = TimeSource.Monotonic) {

    /** What reading is timed by. */
    fun now(): ComparableTimeMark = time.markNow()

    private val mutex = Mutex()

    @Volatile
    var current = Period(null)
        private set

    inner class Period internal constructor(private val sinceClear: TimeMark?) {

        /** An interval in progress at the clear can contribute only its tail, even across a wall clock change. */
        fun remaining(ms: Long): Long = sinceClear?.let { minOf(ms, it.elapsedNow().inWholeMilliseconds) } ?: ms

        suspend fun write(block: suspend () -> Unit) {
            mutex.withLock {
                if (this@Period === current) block()
            }
        }
    }

    /** The transaction must throw on failure. A rolled-back clear leaves pending activity valid. */
    suspend fun clear(transaction: suspend () -> Unit) {
        mutex.withLock {
            transaction()
            current = Period(time.markNow())
        }
    }
}
