package reikai.data.novel.tts

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import reikai.domain.novel.tts.TtsPlayback

class TtsSleepTimerTest {

    private var now = 1_000_000L
    private val sleepTimer = TtsSleepTimer { now }

    private val at get() = sleepTimer.timer.value as SleepTimer.At

    @Test
    fun `a countdown ends its minutes from now`() {
        sleepTimer.setMinutes(15)

        sleepTimer.timer.value shouldBe SleepTimer.At(now + 15 * 60_000L, 15)
    }

    @Test
    fun `a countdown does not fire before its end`() {
        sleepTimer.onPublished(TtsPlayback.Playing)
        sleepTimer.setMinutes(15)
        now += 15 * 60_000L - 1

        sleepTimer.expire() shouldBe false
    }

    @Test
    fun `a countdown fires at its end`() {
        sleepTimer.onPublished(TtsPlayback.Playing)
        sleepTimer.setMinutes(15)
        now += 15 * 60_000L

        sleepTimer.expire() shouldBe true
    }

    /** A call's pause resumes when the call ends, unless the timer's pause, a user one, replaces it. */
    @Test
    fun `a countdown that ends while paused still asks for the pause`() {
        sleepTimer.onPublished(TtsPlayback.Playing)
        sleepTimer.setMinutes(15)
        sleepTimer.onPublished(TtsPlayback.Paused)
        now += 20 * 60_000L

        sleepTimer.expire() shouldBe true
    }

    /** The countdown's tick can run late after the device slept, so resuming must not find it still set. */
    @Test
    fun `a countdown that ended while paused is cleared when reading resumes`() {
        sleepTimer.onPublished(TtsPlayback.Playing)
        sleepTimer.setMinutes(15)
        sleepTimer.onPublished(TtsPlayback.Paused)
        now += 20 * 60_000L

        sleepTimer.onPublished(TtsPlayback.Playing)

        sleepTimer.timer.value shouldBe SleepTimer.Off
    }

    @Test
    fun `a countdown still running when reading resumes is kept`() {
        sleepTimer.onPublished(TtsPlayback.Playing)
        sleepTimer.setMinutes(15)
        val set = at
        sleepTimer.onPublished(TtsPlayback.Paused)
        now += 5 * 60_000L

        sleepTimer.onPublished(TtsPlayback.Playing)

        sleepTimer.timer.value shouldBe set
    }

    @Test
    fun `a countdown clears once it fires`() {
        sleepTimer.setMinutes(15)
        now += 15 * 60_000L

        val _ = sleepTimer.expire()

        sleepTimer.timer.value shouldBe SleepTimer.Off
    }

    @Test
    fun `the end of chapter timer never fires on the clock`() {
        sleepTimer.setEndOfChapter()
        now += 24 * 60 * 60_000L

        sleepTimer.expire() shouldBe false
    }

    @Test
    fun `a started minute counts as a whole one`() {
        sleepTimer.setMinutes(15)
        now += 30_000L

        sleepTimer.minutesLeft(at) shouldBe 15
    }

    @Test
    fun `the next tick comes when the minutes left change`() {
        sleepTimer.setMinutes(15)
        now += 20_000L

        sleepTimer.untilNextTick(at) shouldBe 40_000L
    }

    @Test
    fun `the next tick on a whole minute is a minute away`() {
        sleepTimer.setMinutes(15)

        sleepTimer.untilNextTick(at) shouldBe 60_000L
    }

    @Test
    fun `stopping clears a countdown`() {
        sleepTimer.setMinutes(30)

        sleepTimer.onPublished(TtsPlayback.Stopped)

        sleepTimer.timer.value shouldBe SleepTimer.Off
    }

    @Test
    fun `a countdown set while stopped starts counting when reading starts`() {
        sleepTimer.onPublished(TtsPlayback.Stopped)
        sleepTimer.setMinutes(15)
        now += 30 * 60_000L
        sleepTimer.onPublished(TtsPlayback.Playing)

        at.endsAt shouldBe now + 15 * 60_000L
    }

    @Test
    fun `playing on keeps a countdown`() {
        sleepTimer.onPublished(TtsPlayback.Playing)
        sleepTimer.setMinutes(30)
        val set = at
        now += 5 * 60_000L

        sleepTimer.onPublished(TtsPlayback.Playing)

        sleepTimer.timer.value shouldBe set
    }

    @Test
    fun `the end of chapter timer is taken at the chapter end`() {
        sleepTimer.setEndOfChapter()

        sleepTimer.takeEndOfChapter() shouldBe true
    }

    @Test
    fun `the end of chapter timer is taken only once`() {
        sleepTimer.setEndOfChapter()
        val _ = sleepTimer.takeEndOfChapter()

        sleepTimer.takeEndOfChapter() shouldBe false
    }

    @Test
    fun `a countdown is not taken at a chapter end`() {
        sleepTimer.setMinutes(15)

        sleepTimer.takeEndOfChapter() shouldBe false
    }

    @Test
    fun `playing on keeps the end of chapter timer`() {
        sleepTimer.setEndOfChapter()

        sleepTimer.onPublished(TtsPlayback.Playing)

        sleepTimer.timer.value shouldBe SleepTimer.EndOfChapter
    }
}
