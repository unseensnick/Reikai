package reikai.domain.track

import eu.kanade.domain.track.store.DelayedTrackingStore
import eu.kanade.tachiyomi.data.track.Tracker
import eu.kanade.tachiyomi.data.track.TrackerManager
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import eu.kanade.tachiyomi.data.database.models.Track as DbTrack

/**
 * Queues the chapter read for [track]'s title ahead of its push, so an unread, an edit or another title bound
 * before the push goes out reaches it. Where rereads are followed the service shows the last chapter read, so
 * this one replaces a higher one waiting, unless the row is past it, when it is never sent.
 */
private fun Tracker.queueRead(track: DbTrack, chapterNumber: Double, queue: DelayedTrackingStore) {
    if (this is RereadPushTracker && followsRereads && chapterNumber > track.last_chapter_read) {
        queue.replace(track.id!!, chapterNumber, track.titleKey)
    } else {
        queue.add(track.id!!, chapterNumber, track.titleKey)
    }
}

/** Each of [tracks] with its service, for those signed in to. */
fun <T> TrackerManager.signedIn(tracks: List<T>, trackerId: (T) -> Long): List<Pair<T, Tracker>> =
    tracks.mapNotNull { track -> get(trackerId(track))?.takeIf { it.isLoggedIn }?.let { track to it } }

/**
 * The push of a chapter just read to [tracks], which both chapter interactors make: queued for every row first
 * ([queueRead]), then [recheck] takes back what was unread before it got here, then [push] sends each row what
 * still waits. Other pushes see the queue only after the recheck. The chapter is queued even when the caller is
 * cut off, as by its screen closing, which leaves [setupJob]'s retry to send it.
 */
suspend fun <T> queueThenPush(
    tracks: suspend () -> List<Pair<T, Tracker>>,
    toDbTrack: (T) -> DbTrack,
    chapterNumber: Double,
    queue: DelayedTrackingStore,
    recheck: suspend () -> Unit,
    setupJob: () -> Unit,
    push: suspend (tracks: List<Pair<T, Tracker>>, onFailure: () -> Unit) -> ChapterPushOutcome,
): ChapterPushOutcome {
    return try {
        val queued = withContext(NonCancellable) {
            queue.settled {
                tracks().also { rows ->
                    rows.forEach { (track, service) -> service.queueRead(toDbTrack(track), chapterNumber, queue) }
                    if (rows.isNotEmpty()) recheck()
                }
            }
        }
        push(queued, setupJob)
    } catch (e: Exception) {
        setupJob()
        throw e
    }
}

/**
 * Sends [track]'s row what waits for it in [queue], for a chapter just read ([queueRead]) and a retry alike.
 * Nothing goes out unless it waits for the title the row has now and the row is behind it, both judged once the
 * lock is held, and what waits is read again after the service has answered, once any unread already made has
 * been worked out: the last moment one can still be heard. It leaves the queue only once sent, so a failure
 * keeps it waiting.
 */
suspend fun Tracker.pushToStoredRow(
    track: DbTrack,
    queue: DelayedTrackingStore,
    reread: suspend (id: Long) -> DbTrack?,
    save: suspend (DbTrack) -> Unit,
) {
    val id = track.id!!
    val _ = TrackRowLock.onStoredRow(track, reread) { row ->
        val title = row.titleKey
        val waiting = queue.settled {
            queue.waiting(id)?.also { if (!it.isFor(title)) queue.remove(id) }
        }?.takeIf { it.isFor(title) } ?: return@onStoredRow
        // In single precision, as some services answer in it, or a 10.2 they hold never counts as reached
        val reached = row.last_chapter_read.toFloat()
        if (waiting.chapter.toFloat() <= reached) {
            queue.settled { queue.removeUpTo(id, row.last_chapter_read) }
            return@onStoredRow
        }
        val refreshed = refresh(row)
        // The refresh can have given the title another id, and may have moved what waits along with it
        val number = queue.settled { queue.waiting(id) }
            ?.takeIf { it.isFor(title) || it.isFor(refreshed.titleKey) }
            ?.chapter?.takeIf { it.toFloat() > reached }
        val pushed = if (number == null) refreshed else pushChapterProgress(refreshed, number)
        queue.settled {
            save(pushed)
            queue.retitle(id, title, pushed.titleKey)
            // Some services answer 10.5 with a whole 10, which must not leave the 10.5 just sent waiting
            queue.removeUpTo(id, maxOf(number ?: 0.0, pushed.last_chapter_read))
        }
    }
}
