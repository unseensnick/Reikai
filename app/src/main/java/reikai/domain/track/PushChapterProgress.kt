package reikai.domain.track

import eu.kanade.tachiyomi.data.track.Tracker
import logcat.LogPriority
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.track.model.TrackDate
import kotlin.time.Clock
import eu.kanade.tachiyomi.data.database.models.Track as DbTrack

/**
 * The trackers one chapter push failed at. Both chapter interactors return it, so a caller that tells
 * the user can name the trackers that refused the push; one that landed needs no word.
 */
data class ChapterPushOutcome(val failed: List<Pair<Tracker, Throwable>>) {

    companion object {
        /** Folds each tracker's result; failures are logged here, as both interactors did before. */
        fun of(results: List<Pair<Tracker, Result<*>>>): ChapterPushOutcome {
            val failed = results.mapNotNull { (tracker, result) -> result.exceptionOrNull()?.let { tracker to it } }
            failed.forEach { (_, error) -> logcat(LogPriority.WARN, error) }
            return ChapterPushOutcome(failed)
        }
    }
}

/**
 * Push [chapterNumber] onto [track], the row just refreshed from the service; returns the row to persist.
 * [firstRead] and [lastRead] are when what waited to be sent was read, null for now.
 *
 * `update` flips the status to reading, so writing back the row that went in loses it. The server-backed trackers
 * re-fetch and return a `TrackSearch` with no local id, which is folded into the caller's row, not put in its place.
 */
suspend fun Tracker.pushChapterProgress(
    track: DbTrack,
    chapterNumber: Double,
    firstRead: TrackDate? = null,
    lastRead: TrackDate? = null,
): DbTrack {
    // Forward only, judged on the refreshed row: the caller's local row can be stale (read on another
    // device). Nothing is sent, status included, and the service's progress comes back to be stored.
    // A deliberate divergence from Mihon, whose push moves the service back to the chapter read.
    val followsRereads = this is RereadPushTracker && followsRereads
    if (chapterNumber <= track.last_chapter_read && !followsRereads) return track
    if (supportsReadingDates && track.status != getCompletionStatus()) {
        // Off zero is the start, whichever chapter that is. An entry already begun gets no date, since its real
        // start is not known, and a date already there is never replaced.
        val startsSeries = track.last_chapter_read <= 0.0 && !TrackFieldMutations.isRereading(this, track)
        if (startsSeries && track.started_reading_date == null) {
            track.started_reading_date = firstRead ?: toTrackDate(Clock.System.now())
        }
        if (track.total_chapters > 0 && chapterNumber.toLong() == track.total_chapters) {
            track.finished_reading_date = lastRead ?: toTrackDate(Clock.System.now())
        }
    }
    track.last_chapter_read = chapterNumber
    val returned = update(track, didReadChapter = true)
    if (returned !== track) {
        track.copyPersonalFrom(returned)
    }
    return track
}
