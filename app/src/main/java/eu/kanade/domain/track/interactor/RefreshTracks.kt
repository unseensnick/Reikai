package eu.kanade.domain.track.interactor

import dev.zacsweers.metro.Inject
import eu.kanade.domain.track.model.toDbTrack
import eu.kanade.domain.track.model.toDomainTrack
import eu.kanade.domain.track.store.DelayedTrackingStore
import eu.kanade.tachiyomi.data.track.Tracker
import eu.kanade.tachiyomi.data.track.TrackerManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.supervisorScope
import reikai.domain.manga.GetTracksInGroup
import reikai.domain.track.TrackRowLock
import reikai.domain.track.titleKey
import tachiyomi.domain.track.interactor.UpsertTrack

@Inject
class RefreshTracks(
    // RK: refresh every tracker bound anywhere in the merged group, not just this source's own rows
    private val getTracks: GetTracksInGroup,
    private val trackerManager: TrackerManager,
    private val upsertTrack: UpsertTrack,
    private val syncChapterProgressWithTrack: SyncChapterProgressWithTrack,
    private val delayedTrackingStore: DelayedTrackingStore, // RK
) {

    /**
     * Fetches updated tracking data from all logged in trackers.
     *
     * @return Failed updates.
     */
    suspend fun await(mangaId: Long): List<Pair<Tracker?, Throwable>> {
        return supervisorScope {
            return@supervisorScope getTracks.await(mangaId)
                .map { it to trackerManager.get(it.trackerId) }
                .filter { (_, service) -> service?.isLoggedIn == true }
                .map { (track, service) ->
                    async(Dispatchers.IO) {
                        return@async try {
                            // RK --> one write of the row at a time, see TrackRowLock
                            val _ = TrackRowLock.onStoredRow(
                                track.toDbTrack(),
                                reread = { getTracks.awaitOne(it)?.toDbTrack() },
                            ) { row ->
                                val title = row.titleKey
                                val previous = row.last_chapter_read
                                val refreshed = service!!.refresh(row)
                                val updatedTrack = refreshed.toDomainTrack()!!
                                delayedTrackingStore.settled {
                                    upsertTrack.await(updatedTrack)
                                    delayedTrackingStore.retitle(updatedTrack.id, title, refreshed.titleKey)
                                }
                                // the row's own manga, since a group row may sit on a sibling source and a
                                // server's chapter numbers belong to the source it serves
                                syncChapterProgressWithTrack.await(
                                    updatedTrack.mangaId,
                                    updatedTrack,
                                    service,
                                    previous,
                                )
                            }
                            // RK <--
                            null
                        } catch (e: Throwable) {
                            service to e
                        }
                    }
                }
                .awaitAll()
                .filterNotNull()
        }
    }
}
