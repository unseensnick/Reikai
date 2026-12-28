package reikai.domain.reader

import io.kotest.matchers.shouldBe
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import reikai.domain.readinglog.ReadingActivity
import kotlin.time.Instant

/** The reading session both readers time into history (mihon 553762fae). */
class ReadSessionClockTest {

    private val activity = ReadingActivity()

    @Test
    fun `a clear while the reader is held discards banked time without restarting it`() = runTest {
        val clock = ReadSessionClock(activity)
        clock.start(at(1_000L))
        clock.hold(true, at(3_000L))

        activity.clear {}
        clock.hold(false, at(8_000L))

        clock.take(at(9_000L), activity.current) shouldBe 1_000L
    }

    @Test
    fun `a delayed save from before a clear leaves the new session running`() = runTest {
        val clock = ReadSessionClock(activity)
        val queued = activity.current
        clock.start(at(1_000L))
        activity.clear {}
        clock.start(at(4_000L))

        clock.take(at(5_000L), queued) shouldBe 0L
        clock.take(at(6_000L), activity.current) shouldBe 2_000L
    }

    @Test
    fun `a session reads its length once`() {
        val clock = ReadSessionClock(activity).apply { start(now = at(1_000L)) }

        clock.take(at(4_000L), activity.current) shouldBe 3_000L
    }

    @Test
    fun `a second save of the same session counts nothing`() {
        val clock = ReadSessionClock(activity).apply { start(now = at(1_000L)) }
        val _ = clock.take(at(4_000L), activity.current)

        clock.take(at(5_000L), activity.current) shouldBe 0L
    }

    /** Read aloud kept the session running through the pause, and that time is the reader's. */
    @Test
    fun `resuming keeps a session that is still running`() {
        val clock = ReadSessionClock(activity).apply { start(now = at(1_000L)) }

        clock.resume(now = at(4_000L))

        clock.take(at(5_000L), activity.current) shouldBe 4_000L
    }

    @Test
    fun `resuming a stopped clock starts it`() {
        val clock = ReadSessionClock(activity).apply { resume(now = at(4_000L)) }

        clock.take(at(5_000L), activity.current) shouldBe 1_000L
    }

    @Test
    fun `a clock that was never started counts nothing`() {
        ReadSessionClock(activity).take(at(5_000L), activity.current) shouldBe 0L
    }

    /** The reader's menu was open from 2 s to 5 s, which is not reading. */
    @Test
    fun `time held counts nothing`() {
        val clock = ReadSessionClock(activity).apply { start(now = at(1_000L)) }
        clock.hold(held = true, now = at(2_000L))
        clock.hold(held = false, now = at(5_000L))

        clock.take(at(6_000L), activity.current) shouldBe 2_000L
    }

    @Test
    fun `a session taken while held counts up to the hold`() {
        val clock = ReadSessionClock(activity).apply { start(now = at(1_000L)) }
        clock.hold(held = true, now = at(3_000L))

        clock.take(at(9_000L), activity.current) shouldBe 2_000L
    }

    /** Coming back to the reader with its menu still open starts nothing until the menu closes. */
    @Test
    fun `a session started while held runs from the release`() {
        val clock = ReadSessionClock(activity).apply { hold(held = true, now = at(1_000L)) }
        clock.resume(now = at(2_000L))
        clock.hold(held = false, now = at(7_000L))

        clock.take(at(8_000L), activity.current) shouldBe 1_000L
    }

    /** The reader was left with its menu still open, so none of that time was reading. */
    @Test
    fun `a session started while held and never released counts nothing`() {
        val clock = ReadSessionClock(activity).apply { hold(held = true, now = at(1_000L)) }
        clock.resume(now = at(2_000L))

        clock.take(at(8_000L), activity.current) shouldBe 0L
    }

    @Test
    fun `releasing a hold with no session starts none`() {
        val clock = ReadSessionClock(activity).apply { hold(held = true, now = at(1_000L)) }
        clock.hold(held = false, now = at(2_000L))

        clock.take(at(8_000L), activity.current) shouldBe 0L
    }

    private fun at(millis: Long) = Instant.fromEpochMilliseconds(millis)
}
