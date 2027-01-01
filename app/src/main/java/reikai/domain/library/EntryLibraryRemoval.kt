package reikai.domain.library

import kotlinx.coroutines.flow.first
import reikai.domain.entry.EntryId
import reikai.domain.local.LocalVolumeHandBack
import reikai.domain.merge.EntryMergeManager
import reikai.domain.track.source.SourceTrackerDispatcher
import kotlin.time.Instant

/**
 * Taking entries out of the library, one sequence for both content types and every surface, in the
 * order of Mihon's details heart: one all-or-nothing favourite write, then the covers. Each leaving entry first gets its own copy of its group's shared tracker, since the
 * hand-out skips non-favourites. Manage sources splits the steps around its Undo window: [takeOut]
 * at once, then [restore] or [finish] when the window closes.
 */
abstract class EntryLibraryRemoval(
    private val mergeManager: EntryMergeManager,
    private val sourceTracker: SourceTrackerDispatcher,
    private val hidden: LibraryHiddenRepository,
    // Deferred: the local volume steps take entries out of the library through this class themselves.
    private val localVolumes: () -> LocalVolumeHandBack,
) {

    /** Takes [ids] out of the library and finishes the removal, answering the ids that left. */
    suspend fun await(ids: List<Long>): List<Long> = takeOut(ids).keys.toList().also { finish(it) }

    /**
     * Takes those of [ids] still in the library out in one write, answering when each had joined it
     * (what [restore] puts back), or nothing when the write failed.
     */
    suspend fun takeOut(ids: List<Long>): Map<Long, Instant> {
        val distinct = ids.distinct()
        val stored = favoritesAt(distinct)
        val joined = distinct.mapNotNull { id -> stored[id]?.let { id to it } }.toMap()
        if (joined.isEmpty()) return emptyMap()
        mergeManager.handOutTrackersBeforeRemoval(joined.keys.toList())
        return joined.takeIf { write(it.mapValues { null }) }.orEmpty()
    }

    /** The hidden library members of [ids]' groups, for [restore]: read before a split or a [takeOut] changes them. */
    suspend fun hiddenWith(ids: List<Long>): Set<Long> {
        val series = ids.flatMapTo(ids.toHashSet()) { mergeManager.groupLibraryMembers(it) }
        return hidden.subscribe(storedType).first().filterTo(HashSet()) { it in series }
    }

    /**
     * Puts entries [takeOut] removed back in the library with the date each had joined it, answering if it did, and
     * hides [hiddenBefore] again: joining the library shows the whole group (library_hidden.sq), which an Undo of a
     * hidden series' removal never asked for.
     */
    suspend fun restore(joined: Map<Long, Instant>, hiddenBefore: Set<Long>): Boolean = write(joined).also { restored ->
        if (restored && hiddenBefore.isNotEmpty()) hidden.hide(storedType, hiddenBefore.toList())
    }

    /**
     * What a removal does once it is final, after any Undo window: drops the covers, and hands a local series'
     * volumes in other folders back to those folders' own series.
     */
    suspend fun finish(ids: List<Long>) {
        if (ids.isEmpty()) return
        deleteCovers(ids)
        localVolumes().handBack(storedType, ids)
    }

    private suspend fun write(favoriteAt: Map<Long, Instant?>): Boolean = writeFavoriteAt(favoriteAt).also { written ->
        if (written) {
            favoriteAt.forEach { (id, at) ->
                sourceTracker.libraryMembershipChanged(entryId(id), inLibrary = at != null)
            }
        }
    }

    /** The type this removal takes out, which every entry id it writes about is of. */
    abstract val storedType: StoredType

    private fun entryId(id: Long): EntryId = EntryId.of(storedType, id)

    /** When each stored row among [ids] joined the library, in one read; a row not in it or gone is left out. */
    protected abstract suspend fun favoritesAt(ids: List<Long>): Map<Long, Instant>

    /** Writes every library date in [favoriteAt] or none of them. */
    protected abstract suspend fun writeFavoriteAt(favoriteAt: Map<Long, Instant?>): Boolean

    /**
     * Deletes the cached and custom covers of [ids], read in one go, without a new cover key, so the cover
     * on screen does not reload; the key leaves out a custom cover once the entry is out of the library.
     */
    protected abstract suspend fun deleteCovers(ids: List<Long>)
}
