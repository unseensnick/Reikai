package reikai.domain.track

import android.content.Context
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
 * ([sendsProgressTo]) on both, and a failure is toasted rather than thrown.
 */
suspend fun Tracker.pushTrackEdit(
    context: Context,
    track: DbTrack,
    reread: suspend (id: Long) -> DbTrack?,
    persist: suspend (DbTrack) -> Unit,
    edit: (DbTrack) -> Unit,
): Unit =
    withIOContext {
        try {
            val _ = TrackRowLock.onStoredRow(track, reread) { row ->
                edit(row)
                if (sendsProgressTo(this@pushTrackEdit, row.last_chapter_read)) {
                    val _ = update(row)
                }
                persist(row)
            }
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e) { "Failed to update remote track data id=$id" }
            withUIContext { context.toast(context.trackerErrorMessage(name, e)) }
        }
    }
