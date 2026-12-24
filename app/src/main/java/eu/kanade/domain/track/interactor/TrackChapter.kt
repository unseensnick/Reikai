package eu.kanade.domain.track.interactor

import android.content.Context
import dev.zacsweers.metro.Inject
import eu.kanade.domain.track.model.toDbTrack
import eu.kanade.domain.track.model.toDomainTrack
import eu.kanade.domain.track.service.DelayedTrackingUpdateWorker
import eu.kanade.domain.track.store.DelayedTrackingStore
import eu.kanade.tachiyomi.data.track.EnhancedTracker
import eu.kanade.tachiyomi.data.track.TrackerManager
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import reikai.domain.manga.GetTracksInGroup
import reikai.domain.track.ChapterPushOutcome
import reikai.domain.track.pushToStoredRow
import tachiyomi.domain.track.interactor.UpsertTrack
import tachiyomi.domain.track.model.Track

@Inject
class TrackChapter(
    // RK --> the reader keys on the chapter's own manga, which differs across a merged group, so the
    // group's tracks are read as one; the "is this tracker behind?" guard below would otherwise see a
    // sibling's stale row and push the remote service backwards.
    private val getTracks: GetTracksInGroup,
    // RK <--
    private val trackerManager: TrackerManager,
    private val upsertTrack: UpsertTrack,
    private val delayedTrackingStore: DelayedTrackingStore,
) {

    // RK: returns the trackers the push failed at, so the mark-read toast can name them
    suspend fun await(
        context: Context,
        mangaId: Long,
        chapterNumber: Double,
        setupJobOnFailure: Boolean = true,
        // RK -->
    ): ChapterPushOutcome = push(mangaId, getTracks.await(mangaId), chapterNumber) {
        if (setupJobOnFailure) DelayedTrackingUpdateWorker.setupTask(context)
    }
    // RK <--

    // RK --> the delayed-tracking drain's push, of the queued row alone. The queue keeps the number read but
    // not which source of a merged series it was read on, so no other row can be judged against it: a
    // server tracker on that row's source would take a sibling source's numbering. Upstream retried every
    // tracker of the row's entry.
    suspend fun retry(track: Track): ChapterPushOutcome =
        push(track.mangaId, listOf(track), chapterNumber = null) {}

    // [mangaId] is the entry the chapter was read on, [tracks] the rows to push to. A null [chapterNumber]
    // sends what the queue holds.
    private suspend fun push(
        mangaId: Long,
        tracks: List<Track>,
        chapterNumber: Double?,
        onFailure: () -> Unit,
    ): ChapterPushOutcome {
        return coroutineScope {
            // RK <--
            tracks.mapNotNull { track ->
                val service = trackerManager.get(track.trackerId)
                // RK: whether the row is behind is judged in pushToStoredRow, once nothing else writes it
                if (service == null || !service.isLoggedIn) return@mapNotNull null
                // RK: a server's chapter numbers belong to the source it serves, so a group row a server
                // tracker holds on a sibling source never takes the number read here
                if (service is EnhancedTracker && track.mangaId != mangaId) return@mapNotNull null

                // RK: each result keyed by its tracker, for ChapterPushOutcome
                async {
                    service to runCatching {
                        try {
                            // RK --> pushed through the shared kernels, which keep the status and start date
                            // the tracker's update wrote, where upstream saved the row it sent, start the
                            // series on a first push of any chapter, where upstream needs 1, never move the
                            // refreshed service back, where upstream sends any chapter, and queue a failure
                            service.pushToStoredRow(
                                track = track.toDbTrack(),
                                chapterNumber = chapterNumber,
                                queue = delayedTrackingStore,
                                reread = { id -> getTracks.awaitOne(id)?.toDbTrack() },
                                save = { upsertTrack.await(it.toDomainTrack(idRequired = true)!!) },
                            )
                            // RK <--
                        } catch (e: Exception) {
                            onFailure() // RK
                            throw e
                        }
                    }
                }
            }
                .awaitAll()
                .let(ChapterPushOutcome::of) // RK: logs the failures as upstream's forEach did
        }
    }
}
