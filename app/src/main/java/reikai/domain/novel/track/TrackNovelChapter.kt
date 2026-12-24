package reikai.domain.novel.track

import android.content.Context
import dev.zacsweers.metro.Inject
import eu.kanade.tachiyomi.data.track.TrackerManager
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import reikai.domain.novel.interactor.GetNovelTracks
import reikai.domain.novel.interactor.UpsertNovelTrack
import reikai.domain.novel.model.NovelTrack
import reikai.domain.track.ChapterPushOutcome
import reikai.domain.track.pushToStoredRow

/**
 * Novel twin of [eu.kanade.domain.track.interactor.TrackChapter], pinned by the [pushToStoredRow]
 * kernel both call: pushes a freshly read chapter number to every bound, logged-in tracker that is
 * behind, persisting to `novel_tracks`. On failure the update is queued in [NovelDelayedTrackingStore]
 * for [NovelDelayedTrackingUpdateWorker] to retry when online. Merge-aware via [GetNovelTracks.awaitGroup]:
 * a track bound on one source of a merged novel still advances when a sibling source's chapter is read,
 * since the reader keys on the chapter's own novel id, which differs across the group.
 */
@Inject
class TrackNovelChapter(
    private val getNovelTracks: GetNovelTracks,
    private val trackerManager: TrackerManager,
    private val upsertNovelTrack: UpsertNovelTrack,
    private val delayedTrackingStore: NovelDelayedTrackingStore,
) {

    suspend fun await(
        context: Context,
        novelId: Long,
        chapterNumber: Double,
        setupJobOnFailure: Boolean = true,
    ): ChapterPushOutcome = push(getNovelTracks.awaitGroup(novelId), chapterNumber) {
        if (setupJobOnFailure) NovelDelayedTrackingUpdateWorker.setupTask(context)
    }

    /** The delayed-tracking drain's push, of the queued row alone, as `TrackChapter.retry` does. */
    suspend fun retry(track: NovelTrack): ChapterPushOutcome = push(listOf(track), chapterNumber = null) {}

    // A null [chapterNumber] sends what the queue holds
    private suspend fun push(
        tracks: List<NovelTrack>,
        chapterNumber: Double?,
        onFailure: () -> Unit,
    ): ChapterPushOutcome {
        return coroutineScope {
            tracks.mapNotNull { track ->
                val service = trackerManager.get(track.trackerId)
                if (service == null || !service.isLoggedIn) return@mapNotNull null

                async {
                    service to runCatching {
                        try {
                            service.pushToStoredRow(
                                track = track.toDbTrack(),
                                chapterNumber = chapterNumber,
                                queue = delayedTrackingStore,
                                reread = { id -> getNovelTracks.awaitOne(id)?.toDbTrack() },
                                save = { val _ = upsertNovelTrack.await(it.toNovelTrack(idRequired = true)!!) },
                            )
                        } catch (e: Exception) {
                            onFailure()
                            throw e
                        }
                    }
                }
            }
                .awaitAll()
                .let(ChapterPushOutcome::of)
        }
    }
}
