package eu.kanade.domain.track.interactor

import dev.zacsweers.metro.Inject
import eu.kanade.domain.track.model.toDbTrack
import eu.kanade.domain.track.model.toDomainTrack
import eu.kanade.tachiyomi.data.database.models.Track
import eu.kanade.tachiyomi.data.track.EnhancedTracker // RK
import eu.kanade.tachiyomi.data.track.Tracker
import eu.kanade.tachiyomi.source.Source
import reikai.domain.track.BindChapter
import reikai.domain.track.TrackRowLock
import reikai.domain.track.TrackedChapterNumber
import reikai.domain.track.autobind.AutoBindEntry // RK
import reikai.domain.track.autobind.AutoBindTrackers // RK
import reikai.domain.track.autobind.bindOnAdd // RK
import reikai.domain.track.bindBackfill
import reikai.domain.track.bindFinishDate
import reikai.domain.track.canReportChapter
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.domain.chapter.interactor.GetChaptersByMangaId
import tachiyomi.domain.history.interactor.GetHistory
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.track.interactor.GetTracks
import tachiyomi.domain.track.interactor.UpsertTrack

@Inject
class AddTracks(
    private val upsertTrack: UpsertTrack,
    private val syncChapterProgressWithTrack: SyncChapterProgressWithTrack,
    private val getChaptersByMangaId: GetChaptersByMangaId,
    private val getHistory: GetHistory,
    // RK -->
    private val autoBindTrackers: AutoBindTrackers,
    private val getTracks: GetTracks,
    private val trackedNumber: TrackedChapterNumber,
    // RK <--
) {

    // TODO: update all trackers based on common data
    suspend fun bind(tracker: Tracker, item: Track, mangaId: Long) = withIOContext {
        val allChapters = getChaptersByMangaId.await(mangaId)
        val hasReadChapters = allChapters.any { it.read }
        val _ = tracker.bind(item, hasReadChapters)

        var track = item.toDomainTrack(idRequired = false) ?: return@withIOContext

        // RK --> after any write of the row this binding replaces, whose save would put the old one back; read
        // again from here on, so each step below works from what the one before it stored
        TrackRowLock.around((stored(mangaId, tracker) ?: track).toDbTrack()) { upsertTrack.await(track) }
        track = stored(mangaId, tracker) ?: track
        // RK <--

        // TODO: merge into [SyncChapterProgressWithTrack]?
        // Update chapter progress if newer chapters marked read locally
        // RK --> the rule is a kernel the novel bind calls too
        val backfill = bindBackfill(
            // Read again: one of this source read during the bind was queued for the title replaced, and counts
            // here in the run
            getChaptersByMangaId.await(mangaId).let { chapters ->
                chapters.zip(trackedNumber.ofManga(chapters)) { chapter, number -> BindChapter(number, chapter.read) }
            },
            track.lastChapterRead,
            track.startDate,
        ) { getHistory.await(mangaId).map { it.readAt } }
        // Enhanced trackers receive their own source's mapping in the sync below.
        backfill.lastChapterRead?.takeIf { tracker !is EnhancedTracker && tracker.canReportChapter(it) }?.let {
            tracker.setRemoteLastChapterRead(track.toDbTrack(), it.toInt())
        }
        backfill.startDate?.let {
            tracker.setRemoteStartDate(track.toDbTrack(), tracker.toTrackDate(it))
        }
        tracker.bindFinishDate(track.finishDate, (stored(mangaId, tracker) ?: track).finishDate) {
            getHistory.await(mangaId).map { it.readAt }
        }?.let { tracker.setRemoteFinishDate(track.toDbTrack(), it) }
        // RK <--

        // RK --> on the stored row too, for the server trackers it writes back to
        val _ = TrackRowLock.onStoredRow(
            (stored(mangaId, tracker) ?: track).toDbTrack(),
            reread = { getTracks.awaitOne(it)?.toDbTrack() },
        ) { row -> syncChapterProgressWithTrack.await(mangaId, row.toDomainTrack(idRequired = false)!!, tracker) }
        // RK <--
    }

    // RK
    private suspend fun stored(mangaId: Long, tracker: Tracker) =
        getTracks.await(mangaId).firstOrNull { it.trackerId == tracker.id }

    suspend fun bindEnhancedTrackers(manga: Manga, source: Source) = withIOContext {
        // RK --> the routine novels bind through too; which trackers take part is the capability's call
        bindOnAdd(AutoBindEntry.Manga(manga, source), autoBindTrackers.loggedIn()) { candidate, track ->
            track.manga_id = manga.id
            val _ = candidate.tracker.bind(track)
            upsertTrack.await(track.toDomainTrack(idRequired = false)!!)

            syncChapterProgressWithTrack.await(
                manga.id,
                track.toDomainTrack(idRequired = false)!!,
                candidate.tracker,
            )
        }
        // RK <--
    }
}
