package reikai.domain.track

import android.content.Context
import eu.kanade.domain.track.store.DelayedTrackingStore
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import kotlinx.datetime.LocalDate
import org.junit.jupiter.api.Test
import reikai.novel.download.FakeSharedPreferences
import tachiyomi.domain.track.model.TrackDate

/** What waits for a tracker row, and for which title. The novel queue is this store over another file. */
class DelayedTrackingStoreTest {

    private val file = FakeSharedPreferences()
    private val queue = DelayedTrackingStore(
        mockk<Context> { every { getSharedPreferences(any(), any()) } returns file },
    )

    /** A bare number names no title, so it goes to whatever its row is bound to, as it did then. */
    @Test
    fun `a chapter an older version queued still waits`() {
        file.edit().putFloat("1", 10.1f).apply()

        queue.waiting(1L)?.chapter shouldBe 10.1
        queue.waiting(1L)?.isFor("any") shouldBe true
        queue.getItems().map { it.trackId to it.lastChapterRead } shouldBe listOf(1L to 10.1f)
    }

    @Test
    fun `a chapter for another title replaces a higher one waiting`() {
        queue.add(1L, 12.0, "old")
        queue.add(1L, 3.0, "new")

        queue.waiting(1L)?.chapter shouldBe 3.0
        queue.waiting(1L)?.isFor("old") shouldBe false
    }

    @Test
    fun `a lower chapter for the same title leaves the higher one waiting`() {
        queue.add(1L, 12.0, "title")
        queue.add(1L, 3.0, "title")

        queue.waiting(1L)?.chapter shouldBe 12.0
    }

    /** Komga and Kavita rows are known by address, which holds what a number does not. */
    @Test
    fun `a title known by address reads back whole`() {
        queue.add(1L, 12.0, "6:http://server/api/v1/series/a b")

        queue.waiting(1L)?.title shouldBe "6:http://server/api/v1/series/a b"
    }

    @Test
    fun `lowering never raises what waits`() {
        queue.add(1L, 12.0, "title")

        queue.lower(1L, 15.0)

        queue.waiting(1L)?.chapter shouldBe 12.0
    }

    @Test
    fun `a chapter an older version queued takes the title of the next one read`() {
        file.edit().putFloat("1", 12f).apply()

        queue.add(1L, 3.0, "title")

        queue.waiting(1L) shouldBe DelayedTrackingStore.Waiting(12.0, "title", null, null)
    }

    /** The chapter unread was the one read since, so what is left of it is too. */
    @Test
    fun `a chapter read since a moment and then lowered is still kept`() {
        val before = queue.mark()
        queue.add(1L, 13.0, "title")
        queue.lower(1L, 11.0)

        queue.keepSince(1L, before)

        queue.waiting(1L)?.chapter shouldBe 11.0
    }

    @Test
    fun `what waits for another title is not among a title's rows`() {
        queue.add(1L, 12.0, "title")
        queue.add(2L, 12.0, "title")
        queue.add(3L, 12.0, "other")

        queue.rowsWaitingFor(1L, "title").toSet() shouldBe setOf(1L, 2L)
    }

    @Test
    fun `a chapter an older version queued is among its row's titles`() {
        file.edit().putFloat("1", 12f).apply()

        queue.rowsWaitingFor(1L, "title") shouldBe listOf(1L)
    }

    @Test
    fun `a chapter without a number is not queued`() {
        queue.add(1L, -1.0, "title")

        queue.waiting(1L) shouldBe null
    }

    @Test
    fun `what waits keeps the day of its first and of its highest chapter`() {
        queue.add(1L, 3.0, "title", MONDAY)
        queue.add(1L, 5.0, "title", TUESDAY)
        queue.add(1L, 4.0, "title", FRIDAY)

        queue.waiting(1L) shouldBe DelayedTrackingStore.Waiting(5.0, "title", MONDAY, TUESDAY)
        queue.getItems().map { it.trackId } shouldBe listOf(1L)
        queue.rowsWaitingFor(1L, "title") shouldBe listOf(1L)
    }

    @Test
    fun `another title starts with its own day`() {
        queue.add(1L, 12.0, "old", MONDAY)
        queue.add(1L, 3.0, "new", TUESDAY)

        queue.waiting(1L) shouldBe DelayedTrackingStore.Waiting(3.0, "new", TUESDAY, TUESDAY)
    }

    @Test
    fun `nothing is left of a chapter that was sent`() {
        queue.add(1L, 12.0, "title", MONDAY)
        queue.remove(1L)

        file.all.isEmpty() shouldBe true
    }

    private companion object {
        val MONDAY = TrackDate.Day(LocalDate(2026, 3, 2))
        val TUESDAY = TrackDate.Day(LocalDate(2026, 3, 3))
        val FRIDAY = TrackDate.Day(LocalDate(2026, 3, 6))
    }
}
