package reikai.domain.track

import eu.kanade.domain.track.store.DelayedTrackingStore
import logcat.LogPriority
import tachiyomi.core.common.util.system.logcat

/**
 * Whether marking the chapters numbered [unread] as unread takes back progress that [reached] a chapter. It
 * does not when no unread chapter has a position (a prologue), when they are all above [reached] (never
 * counted), or when [stillRead], the highest chapter still read, is at or above them all. A null [reached] is
 * progress nobody knows. In single precision, as the queue keeps it.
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
 * does. A failed read of them keeps it waiting. Runs under the row's [TrackRowLock], so a push that is failing
 * has queued its chapter by then.
 */
internal suspend fun DelayedTrackingStore.lowerTakenBack(
    trackId: Long,
    unread: suspend () -> List<Double>,
    stillRead: suspend () -> List<Double>,
) {
    val waiting = waiting(trackId) ?: return
    try {
        val highest = highestStillRead(stillRead(), { true }, { it })
        if (unreadTakesBack(unread(), highest, waiting)) lower(trackId, waiting, highest)
    } catch (e: Exception) {
        logcat(LogPriority.WARN, e) { "Could not tell whether an unread takes back the progress waiting" }
    }
}
