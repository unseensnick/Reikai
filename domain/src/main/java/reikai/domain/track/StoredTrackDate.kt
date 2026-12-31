package reikai.domain.track

import kotlinx.datetime.LocalTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import tachiyomi.domain.track.model.TrackDate
import kotlin.time.Duration.Companion.hours
import kotlin.time.Instant

/** Kitsu and Hikka, which keep the exact time of a reading date where the others keep a day. */
private val TRACKERS_KEEPING_TIMES = setOf(3L, 10L)

private const val QUARTER_HOUR_MILLIS = 900_000L

/**
 * The reading date an older version stored as [instant], from a backup. 96.sqm reads the library's own by the same
 * rule: a day was stored as its midnight, so one that is no midnight in [timeZone], yet falls on a quarter of an
 * hour, was stored in another time zone, and the nearest midnight in UTC is its day, except east of
 * UTC+12, where it comes out a day early.
 */
fun trackDateOf(instant: Instant, trackerId: Long, timeZone: TimeZone): TrackDate {
    if (trackerId in TRACKERS_KEEPING_TIMES) return TrackDate.Moment(instant)
    val local = instant.toLocalDateTime(timeZone)
    val fromAnotherZone = instant.toEpochMilliseconds() % QUARTER_HOUR_MILLIS == 0L && local.time != LocalTime(0, 0)
    return TrackDate.Day(if (fromAnotherZone) (instant + 12.hours).toLocalDateTime(TimeZone.UTC).date else local.date)
}
