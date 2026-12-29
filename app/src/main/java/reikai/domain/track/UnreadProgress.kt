package reikai.domain.track

import eu.kanade.domain.track.store.DelayedTrackingStore
import eu.kanade.tachiyomi.data.track.Tracker
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import logcat.LogPriority
import logcat.asLog
import logcat.logcat
import reikai.domain.chapter.chapterCoverage
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.core.common.util.system.logcat
import eu.kanade.tachiyomi.data.database.models.Track as DbTrack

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
 * Runs an unread's [takeBack] of what waits, then [afterwards]. Undispatched, so a push that reads the queue from
 * here on waits for it. [scope] is the app's, since the screen may be closed before it is done. A failure, which a
 * tracker's site can cause, is logged and never crashes a debug build.
 */
internal fun DelayedTrackingStore.launchTakeBack(
    scope: CoroutineScope,
    takeBack: suspend () -> Unit,
    afterwards: suspend () -> Unit = {},
) {
    val logFailure = CoroutineExceptionHandler { _, e -> logcat(LogPriority.WARN, e) }
    scope.launch(logFailure, CoroutineStart.UNDISPATCHED) {
        settled { withIOContext { takeBack() } }
        afterwards()
    }
}

/**
 * Lowers the chapter waiting for [track]'s title, on whichever row, to the highest one still read when an unread
 * took it back, so the ones read below it still go out, or drops it when none is. [stillRead] is asked per row
 * waiting, since another copy in the library may still have its chapter read. It and [unread] are numbered as a
 * push sends them ([TrackedChapterNumber]). A failed read of them keeps it waiting. Called with the queue
 * [DelayedTrackingStore.settled], and not under the row's [TrackRowLock], which a push holds while it sends.
 */
internal suspend fun DelayedTrackingStore.lowerTakenBack(
    track: DbTrack,
    service: Tracker,
    coverage: Sequence<String?>,
    unread: suspend () -> List<Double>,
    stillRead: suspend (rowId: Long) -> List<Double>,
) {
    try {
        val rows = rowsWaitingFor(track.id!!, track.titleKey).ifEmpty { return }
        val format = service.reportingFormat(track.tracking_url)
        val numbers = unread().filter(format::canTrackRead)
        // Two separate unreads can both reach the database before either reaches the queue.
        // Replaying one part cannot reconstruct completion then. Only count its confirmed number
        // when the queue itself shows that chapter was reached.
        val split = coverage.mapNotNull(::chapterCoverage).filter { it.total > 1 }.map { it.first.toDouble() }.toSet()
        rows.forEach { row ->
            val queued = waiting(row)?.takeIf { it.isFor(track.titleKey) }?.chapter ?: return@forEach
            val highest = highestStillRead(stillRead(row), format::canTrackRead, { it })
            val affected = if (queued in split) numbers + queued else numbers
            if (unreadTakesBack(affected, highest, queued)) lower(row, highest)
        }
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
