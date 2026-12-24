package reikai.domain.track

import eu.kanade.domain.track.store.DelayedTrackingStore
import eu.kanade.tachiyomi.data.track.Tracker
import eu.kanade.tachiyomi.data.database.models.Track as DbTrack

/**
 * One chapter push to [track]'s row, which both chapter interactors make. [chapterNumber] is the chapter read,
 * or null for a queued retry, which sends whatever [queue] holds for the row by then: another push may have
 * sent it already. Nothing goes out unless the row is behind, judged on the row as it is once the lock is
 * held. A failure is queued and thrown, queued before the row is let go when the push had its turn, or an
 * unread waiting for it would find nothing to drop.
 */
suspend fun Tracker.pushToStoredRow(
    track: DbTrack,
    chapterNumber: Double?,
    queue: DelayedTrackingStore,
    reread: suspend (id: Long) -> DbTrack?,
    save: suspend (DbTrack) -> Unit,
) {
    val id = track.id!!
    var queued = false
    fun keepWaiting() {
        if (!queued) chapterNumber?.let { queue.add(id, it) }
        queued = true
    }
    try {
        val _ = TrackRowLock.onStoredRow(track, reread) { row ->
            val number = chapterNumber ?: queue.waiting(id) ?: return@onStoredRow
            // In the queue's own precision, or a waiting 10.1 never counts as reached
            if (number.toFloat() <= row.last_chapter_read.toFloat()) {
                queue.removeUpTo(id, row.last_chapter_read)
                return@onStoredRow
            }
            val pushed = try {
                pushChapterProgress(refresh(row), number).also { save(it) }
            } catch (e: Exception) {
                keepWaiting()
                throw e
            }
            // Where rereads are followed the service shows the last chapter read, so this one replaces a
            // higher one still waiting; anywhere else that one is progress not sent yet
            if (this is RereadPushTracker && followsRereads) {
                queue.remove(id)
            } else {
                // Some services answer 10.5 with a whole 10, which must not leave the 10.5 just sent waiting
                queue.removeUpTo(id, maxOf(number, pushed.last_chapter_read))
            }
        }
    } catch (e: Exception) {
        keepWaiting()
        throw e
    }
}
