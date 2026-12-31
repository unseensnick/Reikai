package reikai.domain.track

import io.kotest.matchers.shouldBe
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.datetime.atStartOfDayIn
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import tachiyomi.domain.track.model.TrackDate
import kotlin.time.Instant

class StoredTrackDateTest {

    private val day = LocalDate(2026, 7, 14)

    @ParameterizedTest
    @CsvSource(
        "Europe/Berlin, Europe/Berlin",
        "Asia/Tokyo, America/New_York",
        "America/Los_Angeles, Asia/Kolkata",
        "Asia/Kathmandu, UTC",
        "Pacific/Auckland, Europe/London",
    )
    fun `a day keeps its date whichever zone it was stored and read in`(stored: String, read: String) {
        val midnight = day.atStartOfDayIn(TimeZone.of(stored))

        trackDateOf(midnight, trackerId = 1L, TimeZone.of(read)) shouldBe TrackDate.Day(day)
    }

    @Test
    fun `a time that is no midnight anywhere is the day it was here`() {
        val evening = Instant.parse("2026-07-14T22:31:07Z")

        trackDateOf(evening, trackerId = 1L, TimeZone.of("Asia/Tokyo")) shouldBe TrackDate.Day(LocalDate(2026, 7, 15))
    }

    @ParameterizedTest
    @CsvSource("3", "10")
    fun `a tracker that keeps the time keeps it`(trackerId: Long) {
        val instant = Instant.parse("2026-07-14T22:31:07Z")

        trackDateOf(instant, trackerId, TimeZone.of("Asia/Tokyo")) shouldBe TrackDate.Moment(instant)
    }
}
