package reikai.presentation.track

import eu.kanade.tachiyomi.ui.manga.track.TrackSelectableDates
import eu.kanade.tachiyomi.ui.manga.track.TrackSelectableTimes
import eu.kanade.tachiyomi.util.lang.toLocalDate
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.TimeZoneContext
import kotlinx.datetime.toLocalDateTime
import tachiyomi.domain.track.model.Track
import tachiyomi.domain.track.model.TrackDate
import kotlin.time.Clock

/**
 * What the reading date page offers for [track]'s start or finish: upstream's TrackDateSelectorViewModel without its
 * track, which the page here loads first. [needsTime] is for a tracker that keeps the exact time.
 */
class TrackDatePicker(
    private val track: Track,
    private val start: Boolean,
    val needsTime: Boolean,
    private val timeZone: TimeZone = TimeZoneContext.System.currentTimeZone(),
    private val clock: Clock = Clock.System,
) {
    val selectableDates = TrackSelectableDates(
        start = start,
        startDate = track.startDate?.toLocalDate(timeZone),
        finishDate = track.finishDate?.toLocalDate(timeZone),
        today = clock.now().toLocalDate(timeZone),
    )

    private val initial =
        ((if (start) track.startDate else track.finishDate)?.toInstant(timeZone) ?: clock.now())
            .toLocalDateTime(timeZone)
    val initialDate: LocalDate = selectableDates.closestTo(initial.date)
    val initialTime: LocalTime = initial.time

    fun closestTime(date: LocalDate, time: LocalTime): LocalTime = selectableTimes(date).closestTo(time)

    /** The date to store, or null for one that is not allowed. */
    fun select(date: LocalDate, time: LocalTime?): TrackDate? {
        // A start the service holds in the future would otherwise be offered as the finish
        if (time == null) return TrackDate.Day(date).takeIf { date <= clock.now().toLocalDate(timeZone) }
        return selectableTimes(date).select(time)?.let(TrackDate::Moment)
    }

    private fun selectableTimes(date: LocalDate) = TrackSelectableTimes(
        date = date,
        start = start,
        startDate = track.startDate?.toInstant(timeZone),
        finishDate = track.finishDate?.toInstant(timeZone),
        now = clock.now(),
        timeZone = timeZone,
    )
}
