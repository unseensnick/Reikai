package reikai.domain.track

import android.content.Context
import eu.kanade.domain.track.store.DelayedTrackingStore
import eu.kanade.tachiyomi.data.track.Tracker
import eu.kanade.tachiyomi.util.system.toast
import logcat.LogPriority
import reikai.presentation.track.trackerErrorMessage
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.core.common.util.lang.withUIContext
import tachiyomi.core.common.util.system.logcat
import eu.kanade.tachiyomi.data.database.models.Track as DbTrack

/**
 * Make one [edit] to the stored row, push it to the tracker and persist it through [persist], the content
 * type's own table. The edit lands on the row [reread] finds, not on [track], the copy the sheet holds. Both
 * the manga and the novel writer end here, so a server binding nobody has started is kept from its 0
 * ([sendsProgressTo]) on both, and a failure is toasted rather than thrown. An edit that sets the chapter
 * passes [replacesWaiting]: once saved it is newer than whatever was queued before it was made, even a higher
 * chapter waiting in [queue], which would otherwise go out later and undo it.
 */
suspend fun Tracker.pushTrackEdit(
    context: Context,
    track: DbTrack,
    reread: suspend (id: Long) -> DbTrack?,
    persist: suspend (DbTrack) -> Unit,
    queue: DelayedTrackingStore,
    replacesWaiting: Boolean = false,
    edit: (DbTrack) -> Unit,
): Unit =
    withIOContext {
        val made = queue.mark()
        try {
            val _ = TrackRowLock.onStoredRow(track, reread) { row ->
                val title = row.titleKey
                edit(row)
                if (sendsProgressTo(this@pushTrackEdit, row.last_chapter_read)) {
                    val _ = update(row)
                }
                queue.settled {
                    persist(row)
                    val id = row.id ?: return@settled
                    if (replacesWaiting) {
                        // The edit can have put the title's id right, on every copy's entry (Kitsu)
                        setOf(title, row.titleKey).flatMap { queue.rowsWaitingFor(id, it) }
                            .forEach { queue.keepSince(it, made) }
                    }
                    queue.retitle(id, title, row.titleKey)
                }
            }
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e) { "Failed to update remote track data id=$id" }
            withUIContext { context.toast(context.trackerErrorMessage(name, e)) }
        }
    }
