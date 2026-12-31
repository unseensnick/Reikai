package reikai.presentation.track

import io.kotest.matchers.shouldBe
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalTime
import kotlinx.datetime.TimeZone
import org.junit.jupiter.api.Test
import tachiyomi.domain.track.model.Track
import tachiyomi.domain.track.model.TrackDate
import kotlin.time.Clock
import kotlin.time.Instant

class TrackDatePickerTest {

    private val now = Instant.parse("2026-03-09T21:30:00Z")
    private val today = LocalDate(2026, 3, 10)

    @Test
    fun `today in the user's zone can be picked where UTC is still on the day before`() {
        picker(start = true).run {
            initialDate shouldBe today
            select(today, null) shouldBe TrackDate.Day(today)
        }
    }

    @Test
    fun `a start in the future is not confirmed as the finish`() {
        val future = TrackDate.Day(LocalDate(2027, 2, 1))

        picker(start = false, startDate = future).run { select(initialDate, null) shouldBe null }
    }

    @Test
    fun `a tracker that keeps the time stores the moment picked`() {
        picker(start = true, needsTime = true).select(today, LocalTime(6, 0)) shouldBe
            TrackDate.Moment(Instant.parse("2026-03-09T21:00:00Z"))
    }

    private fun picker(start: Boolean, startDate: TrackDate? = null, needsTime: Boolean = false) = TrackDatePicker(
        track = Track(
            id = 1L, mangaId = 1L, trackerId = 1L, remoteId = 1L, libraryId = null, title = "", lastChapterRead = 0.0,
            totalChapters = 0L, status = 1L, score = 0.0, remoteUrl = "", startDate = startDate, finishDate = null,
            private = false,
        ),
        start = start,
        needsTime = needsTime,
        timeZone = TimeZone.of("Asia/Tokyo"),
        clock = object : Clock {
            override fun now() = now
        },
    )
}
