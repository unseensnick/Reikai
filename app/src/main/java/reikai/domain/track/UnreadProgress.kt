package reikai.domain.track

import eu.kanade.domain.track.store.DelayedTrackingStore
import kotlinx.coroutines.CancellationException
import logcat.LogPriority
import logcat.asLog
import logcat.logcat
import tachiyomi.core.common.util.system.logcat

/**
 * Whether marking the chapters numbered [unread] as unread takes back progress that [reached] a chapter. It
 * does not when no unread chapter has a position (a prologue), when they are all above [reached] (never
 * counted), or when [stillRead], the highest chapter still read, is at or above them all. A null [reached] is
 * progress nobody knows. In single precision, as a tracker may answer in it.
 */
internal fun unreadTakesBack(unread: List<Double>, stillRead: Double?, reached: Double?): Boolean {
    val numbered = unread.filter { it > 0 }.ifEmpty { return false }
    if (reached != null && numbered.min().toFloat() > reached.toFloat()) return false
    return stillRead == null || stillRead < numbered.max()
}

/**
 * Lowers the chapter waiting for [trackId] to the highest one still read when an unread took it back, since the
 * chapters below it were waiting along with it, or drops it when none is. [unread] and [stillRead] are numbered
 * as a push sends them ([TrackedChapterNumber]), since that is what waits, and are asked for only when something
 * does, again when a chapter was read meanwhile. A failed read of them keeps it waiting. Not under the row's
 * [TrackRowLock], which a push holds while it sends: this is what stops it ([pushToStoredRow]).
 */
internal suspend fun DelayedTrackingStore.lowerTakenBack(
    trackId: Long,
    unread: suspend () -> List<Double>,
    stillRead: suspend () -> List<Double>,
) {
    try {
        do {
            val waiting = waiting(trackId) ?: return
            val highest = highestStillRead(stillRead(), { true }, { it })
            val settled = !unreadTakesBack(unread(), highest, waiting.chapter) || lower(trackId, waiting, highest)
        } while (!settled)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        logcat(LogPriority.WARN, e) { "Could not tell whether an unread takes back the progress waiting" }
    }
}

/**
 * Runs [takeBack] over those of [read] whose [stored] row is unread by now. An unread writes the row before it
 * looks at the queue and a push queues before it looks here, so one of the two always sees the other. A chapter
 * the source has dropped since stays read, and so do all of them when the rows cannot be read.
 */
internal suspend fun <C> takeBackUnreadSince(
    read: List<C>,
    stored: suspend () -> List<C>,
    id: (C) -> Long,
    isRead: (C) -> Boolean,
    takeBack: suspend (List<C>) -> Unit,
) {
    try {
        val unread = stored().filterNot(isRead).mapTo(HashSet(), id)
        read.filter { id(it) in unread }.takeIf { it.isNotEmpty() }?.let { takeBack(it) }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        logcat("UnreadProgress", LogPriority.WARN) {
            "Could not tell whether chapters just read are unread again\n${e.asLog()}"
        }
    }
}
