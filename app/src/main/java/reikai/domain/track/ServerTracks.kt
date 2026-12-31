package reikai.domain.track

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject
import eu.kanade.tachiyomi.data.track.EnhancedTracker
import eu.kanade.tachiyomi.data.track.TrackerManager
import tachiyomi.domain.manga.interactor.GetManga
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.domain.track.model.Track

/**
 * Whether a server's tracker (Komga, Kavita, Suwayomi) holds a row on the source it serves, null for a row of any other
 * tracker. Such a row counts that source alone, so it is never one of a group's to share or copy; an earlier version's
 * split copied it onto the other sources, where it would send the server their numbers.
 */
fun interface ServerTracks {
    suspend fun isOnItsSource(track: Track): Boolean?
}

@Inject
@ContributesBinding(AppScope::class)
class InstalledServerTracks(
    private val trackerManager: () -> TrackerManager,
    private val getManga: GetManga,
    private val sourceManager: SourceManager,
) : ServerTracks {
    override suspend fun isOnItsSource(track: Track): Boolean? {
        val service = trackerManager().get(track.trackerId) as? EnhancedTracker ?: return null
        // A source no longer installed cannot be asked, and is believed
        val source = getManga.await(track.mangaId)?.let { sourceManager.get(it.source) } ?: return true
        return service.accept(source)
    }
}
