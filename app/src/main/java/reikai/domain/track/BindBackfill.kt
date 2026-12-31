package reikai.domain.track

import eu.kanade.tachiyomi.data.track.Tracker
import tachiyomi.domain.track.model.TrackDate
import kotlin.time.Instant

/** One chapter as binding a tracker reads it, [number] being the one a push of it sends ([TrackedChapterNumber]). */
data class BindChapter(val number: Double, val read: Boolean)

/** What binding a tracker pushes from local reading; null leaves the tracker's own value. */
data class BindBackfill(val lastChapterRead: Double?, val startDate: Instant?)

/**
 * Upstream's `AddTracks.bind` rule, which the manga and novel bind both call. Only an entry with a read
 * chapter pushes anything: the highest completed whole chapter the integer setter can send, and the first
 * read as the start date when the tracker has none, ignoring removed history (no read time). [readAts]
 * runs only when that date is wanted.
 */
suspend fun bindBackfill(
    chapters: List<BindChapter>,
    trackLastChapterRead: Double,
    trackStartDate: TrackDate?,
    readAts: suspend () -> List<Instant?>,
): BindBackfill {
    if (chapters.none { it.read }) return BindBackfill(lastChapterRead = null, startDate = null)
    val latestRead = highestStillRead(chapters, { it.read && it.number.toInt().toDouble() == it.number }, { it.number })
        ?.number
    val startDate = if (trackStartDate == null) {
        readAts().filterNotNull().minOrNull()
    } else {
        null
    }
    return BindBackfill(lastChapterRead = latestRead?.takeIf { it > trackLastChapterRead }, startDate = startDate)
}

/**
 * The finish date a bind sets after its push of local progress completed the entry, which dates it today: the last
 * read in the history. A date the entry had [before] stays, and null means nothing needs changing.
 */
suspend fun Tracker.bindFinishDate(
    before: TrackDate?,
    after: TrackDate?,
    readAts: suspend () -> List<Instant?>,
): TrackDate? {
    if (after == before) return null
    return (before ?: readAts().filterNotNull().maxOrNull()?.let(::toTrackDate))?.takeIf { it != after }
}
