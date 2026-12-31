package reikai.domain.novel.track

import android.content.Context
import dev.zacsweers.metro.Inject
import eu.kanade.tachiyomi.data.track.EnhancedTracker
import eu.kanade.tachiyomi.data.track.Tracker
import reikai.domain.novel.interactor.GetNovelTracks
import reikai.domain.novel.interactor.UpsertNovelTrack
import reikai.domain.track.TrackFieldMutations
import reikai.domain.track.TrackWriter
import reikai.domain.track.pushTrackEdit
import tachiyomi.domain.track.model.TrackDate
import eu.kanade.tachiyomi.data.database.models.Track as DbTrack

/**
 * Novel twin of [eu.kanade.tachiyomi.data.track.BaseTracker]'s `setRemoteX` + `updateRemote`, pinned by
 * [TrackFieldMutations] and [pushTrackEdit], the kernels both call: pushes a field change to the remote
 * tracker and persists the result to `novel_tracks` (never `manga_track`), so a novel behaves identically
 * to a manga and inherits any upstream change instead of drifting from a hand-copy.
 */
@Inject
class NovelTrackUpdater(
    private val upsertNovelTrack: UpsertNovelTrack,
    private val getNovelTracks: GetNovelTracks,
    private val context: Context,
    private val delayedTrackingStore: NovelDelayedTrackingStore,
) : TrackWriter {

    override suspend fun setRemoteStatus(tracker: Tracker, track: DbTrack, status: Long) =
        updateRemote(tracker, track) { TrackFieldMutations.applyStatus(tracker, it, status) }

    override suspend fun setRemoteLastChapterRead(tracker: Tracker, track: DbTrack, chapterNumber: Int) =
        setChapter(tracker, track, chapterNumber, replacesWaiting = true)

    /** A bind's catch-up, which the user did not pick, so what waits for the row still goes out. */
    suspend fun backfillLastChapterRead(tracker: Tracker, track: DbTrack, chapterNumber: Int) =
        setChapter(tracker, track, chapterNumber, replacesWaiting = false)

    override suspend fun setRemoteScore(tracker: Tracker, track: DbTrack, scoreString: String) =
        updateRemote(tracker, track) { TrackFieldMutations.applyScore(tracker, it, scoreString) }

    override suspend fun setRemoteStartDate(tracker: Tracker, track: DbTrack, date: TrackDate?) =
        updateRemote(tracker, track) { it.started_reading_date = date }

    override suspend fun setRemoteFinishDate(tracker: Tracker, track: DbTrack, date: TrackDate?) =
        updateRemote(tracker, track) { it.finished_reading_date = date }

    override suspend fun setRemotePrivate(tracker: Tracker, track: DbTrack, private: Boolean) =
        updateRemote(tracker, track) { it.private = private }

    private suspend fun setChapter(
        tracker: Tracker,
        track: DbTrack,
        chapterNumber: Int,
        replacesWaiting: Boolean,
    ) = updateRemote(tracker, track, replacesWaiting) {
        TrackFieldMutations.applyLastChapterRead(tracker, it, chapterNumber)
    }

    private suspend fun updateRemote(
        tracker: Tracker,
        track: DbTrack,
        replacesWaiting: Boolean = false,
        edit: (DbTrack) -> Unit,
    ) {
        require(tracker !is EnhancedTracker)
        tracker.pushTrackEdit(
            context,
            track,
            reread = { getNovelTracks.awaitOne(it)?.toDbTrack() },
            persist = { pushed ->
                pushed.toNovelTrack(idRequired = false)?.let { val _ = upsertNovelTrack.await(it) }
            },
            queue = delayedTrackingStore,
            replacesWaiting = replacesWaiting,
            edit = edit,
        )
    }
}
