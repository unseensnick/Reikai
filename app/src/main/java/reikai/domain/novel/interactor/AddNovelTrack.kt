package reikai.domain.novel.interactor

import dev.zacsweers.metro.Inject
import eu.kanade.tachiyomi.data.track.Tracker
import reikai.domain.novel.NovelChapterRepository
import reikai.domain.novel.NovelHistoryRepository
import reikai.domain.novel.track.NovelTrackUpdater
import reikai.domain.novel.track.toDbTrack
import reikai.domain.novel.track.toNovelTrack
import reikai.domain.track.BindChapter
import reikai.domain.track.TrackRowLock
import reikai.domain.track.TrackedChapterNumber
import reikai.domain.track.bindBackfill
import reikai.domain.track.bindFinishDate
import reikai.domain.track.canReportChapter
import tachiyomi.core.common.util.lang.withIOContext
import eu.kanade.tachiyomi.data.database.models.Track as DbTrack

/**
 * Novel twin of [eu.kanade.domain.track.interactor.AddTracks.bind], pinned by the [bindBackfill] kernel
 * both call: registers a freshly picked tracker entry remotely, persists it to `novel_tracks`, then
 * pushes the local read progress. Nothing pulls the site's progress back into the chapters, as manga's
 * server sync does: that was declined for novels (docs/dev/subsystems/browse-and-sources.md, Decisions).
 */
@Inject
class AddNovelTrack(
    private val upsertNovelTrack: UpsertNovelTrack,
    private val getNovelTracks: GetNovelTracks,
    private val novelTrackUpdater: NovelTrackUpdater,
    private val novelChapterRepository: NovelChapterRepository,
    private val novelHistoryRepository: NovelHistoryRepository,
    private val trackedNumber: TrackedChapterNumber,
) {

    suspend fun bind(tracker: Tracker, item: DbTrack, novelId: Long) = withIOContext {
        val allChapters = novelChapterRepository.getByNovelId(novelId)
        val hasReadChapters = allChapters.any { it.read }
        val _ = tracker.bind(item, hasReadChapters)

        item.manga_id = novelId
        var track = item.toNovelTrack(idRequired = false) ?: return@withIOContext
        // After any write of the row this binding replaces, whose save would put the old one back; read again
        // from here on, so each step below works from what the one before it stored
        TrackRowLock.around((stored(novelId, tracker) ?: track).toDbTrack()) {
            val _ = upsertNovelTrack.await(track)
        }
        track = stored(novelId, tracker) ?: track

        val backfill = bindBackfill(
            // Read again: one of this source read during the bind was queued for the title replaced, and counts
            // here in the run
            novelChapterRepository.getByNovelId(novelId).let { chapters ->
                chapters.zip(trackedNumber.ofNovels(chapters)) { chapter, number -> BindChapter(number, chapter.read) }
            },
            track.lastChapterRead,
            track.startDate,
        ) { novelHistoryRepository.getHistoryByNovelId(novelId).map { it.readAt } }
        backfill.lastChapterRead?.takeIf(tracker::canReportChapter)?.let {
            novelTrackUpdater.backfillLastChapterRead(tracker, track.toDbTrack(), it.toInt())
        }
        backfill.startDate?.let {
            novelTrackUpdater.setRemoteStartDate(tracker, track.toDbTrack(), tracker.toTrackDate(it))
        }
        tracker.bindFinishDate(track.finishDate, (stored(novelId, tracker) ?: track).finishDate) {
            novelHistoryRepository.getHistoryByNovelId(novelId).map { it.readAt }
        }?.let { novelTrackUpdater.setRemoteFinishDate(tracker, track.toDbTrack(), it) }
    }

    private suspend fun stored(novelId: Long, tracker: Tracker) =
        getNovelTracks.await(novelId).firstOrNull { it.trackerId == tracker.id }
}
