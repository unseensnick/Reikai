package reikai.domain.track

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import eu.kanade.tachiyomi.data.database.models.Track as DbTrack

/**
 * One write at a time per tracker entry, from the row it starts out of to the row it saves: a chapter push, a
 * refresh, an edit in the tracking sheet, an unread and a removal. Two of them at once would each work from
 * the old row, and the last to finish would undo the other. Keyed by the service's own entry, which merging,
 * unmerging and the sharing switch cannot change. Not re-entrant, so nothing under it may take it again.
 */
object TrackRowLock {

    private class Lock {
        val mutex = Mutex()
        var users = 0
    }

    private val locks = HashMap<String, Lock>()

    /** How many entries hold a lock now; each goes with its last user, or a library refresh would keep them all. */
    internal val held: Int get() = synchronized(locks) { locks.size }

    /**
     * Runs [write] on [track]'s row as [reread] finds it once the lock is held, answering null when the row is
     * gone: a save is an upsert, which would bind the tracker again. A row not stored yet, as a bind's is, has
     * no id to read again by and is used as given.
     */
    suspend fun <T : Any> onStoredRow(
        track: DbTrack,
        reread: suspend (id: Long) -> DbTrack?,
        write: suspend (DbTrack) -> T,
    ): T? {
        val id = track.id?.takeIf { it > 0 } ?: return around(track) { write(track) }
        var row = track
        while (true) {
            var moved = false
            val written = around(row) {
                val stored = reread(id) ?: return@around null
                // SQLite can reuse an id after removal. The caller still belongs to the old owner and service.
                if (stored.manga_id != track.manga_id || stored.tracker_id != track.tracker_id) return@around null
                // A refresh can give the row another remote id (Kitsu, MangaBaka), and so another lock
                moved = stored.titleKey != row.titleKey
                row = stored
                if (moved) null else write(stored)
            }
            if (!moved) return written
        }
    }

    /** Runs [block] with [track]'s entry locked. */
    suspend fun <T> around(track: DbTrack, block: suspend () -> T): T {
        val key = track.titleKey
        val lock = synchronized(locks) { locks.getOrPut(key, ::Lock).also { it.users++ } }
        try {
            return lock.mutex.withLock { block() }
        } finally {
            synchronized(locks) { if (--lock.users == 0) locks.remove(key) }
        }
    }
}

/** The service's title a row is bound to. Komga and Kavita have no remote id and are known by address. */
val DbTrack.titleKey: String
    get() = if (remote_id != 0L) titleKey(tracker_id, remote_id) else "$tracker_id:$tracking_url"

fun titleKey(trackerId: Long, remoteId: Long): String = "$trackerId:$remoteId"
