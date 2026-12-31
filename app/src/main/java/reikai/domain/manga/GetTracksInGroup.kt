package reikai.domain.manga

import dev.zacsweers.metro.Inject
import kotlinx.coroutines.flow.Flow
import reikai.domain.library.ReikaiLibraryPreferences
import reikai.domain.track.GroupTrackReader
import reikai.domain.track.ServerTracks
import reikai.domain.track.canonicalTracksPerTracker
import tachiyomi.domain.track.interactor.GetTracks
import tachiyomi.domain.track.model.Track

/**
 * Manga binding of [GroupTrackReader]: the tracks bound on any member of a merge group, one per tracker,
 * where Mihon's [GetTracks] reads a single manga. The novel twin is
 * [reikai.domain.novel.interactor.GetNovelTracks.awaitGroup]; both run the same shared reader.
 */
@Inject
class GetTracksInGroup(
    preferences: ReikaiLibraryPreferences,
    private val getTracks: GetTracks,
    mergeManager: MangaMergeManager,
    private val serverTracks: ServerTracks,
) {

    private val reader = GroupTrackReader(
        sharing = preferences.syncTrackerLinksGrouped,
        relatedIds = { mergeManager.relatedIdsList(it) },
        groupChanges = mergeManager.relatedIdsChanges(),
        readOne = { getTracks.await(it) },
        observeOne = { getTracks.subscribe(it) },
        trackerId = Track::trackerId,
        lastChapterRead = Track::lastChapterRead,
    )

    /** One row per tracker, but a server's own on every source of its, as each counts its source alone. */
    suspend fun await(mangaId: Long): List<Track> {
        val rows = groupIds(mangaId).flatMap { getTracks.await(it) }.map { it to serverTracks.isOnItsSource(it) }
        val shared = rows.filter { it.second == null }.map { it.first }
        return canonicalTracksPerTracker(shared, Track::trackerId, Track::lastChapterRead) +
            rows.filter { it.second == true }.map { it.first }
    }

    suspend fun awaitOne(id: Long): Track? = getTracks.awaitOne(id)

    /** The entries a refresh of [mangaId] reaches. */
    suspend fun groupIds(mangaId: Long): List<Long> = reader.groupIds(mangaId)

    fun subscribe(mangaId: Long): Flow<List<Track>> = reader.subscribe(mangaId)
}
