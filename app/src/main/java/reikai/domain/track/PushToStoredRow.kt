package reikai.domain.track

import eu.kanade.domain.track.store.DelayedTrackingStore
import eu.kanade.tachiyomi.data.track.EnhancedTracker
import eu.kanade.tachiyomi.data.track.Tracker
import eu.kanade.tachiyomi.data.track.TrackerManager
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlin.time.Clock
import eu.kanade.tachiyomi.data.database.models.Track as DbTrack

/**
 * Queues the chapter read for [track]'s title ahead of its push, so an unread, an edit or another title bound
 * before the push goes out reaches it. Where rereads are followed the service shows the last chapter read, so
 * this one replaces a higher one waiting, unless the row is past it, when it is never sent.
 */
private suspend fun Tracker.queueRead(
    track: DbTrack,
    chapterNumber: Double,
    queue: DelayedTrackingStore,
    stale: suspend (Double) -> Boolean,
) {
    val id = track.id!!
    val title = track.titleKey
    val follows = this is RereadPushTracker && followsRereads && chapterNumber > track.last_chapter_read
    // Check before taking the maximum, while the queue lock still covers both reads. A failed
    // network refresh can be followed by a restart, when only the stored number survives.
    val higher = queue.waiting(id)?.takeIf { it.isFor(title) && it.chapter > chapterNumber }?.chapter
    // Kept with what waits, or a chapter read offline is dated the day it was sent
    val readDate = toTrackDate(Clock.System.now())
    if (follows || (higher != null && (!reportingFormat(track.tracking_url).canTrackRead(higher) || stale(higher)))) {
        queue.replace(id, chapterNumber, title, readDate)
    } else {
        queue.add(id, chapterNumber, title, readDate)
    }
}

/** Each of [tracks] with its service, for those signed in to. */
fun <T> TrackerManager.signedIn(tracks: List<T>, trackerId: (T) -> Long): List<Pair<T, Tracker>> =
    tracks.mapNotNull { track -> get(trackerId(track))?.takeIf { it.isLoggedIn }?.let { track to it } }

/** Each service and the number it will receive for the selected chapters. */
typealias ConfirmChapterUpdate = suspend (List<Pair<Tracker, Double>>) -> Boolean

/**
 * The push of a chapter just read to [tracks], which both chapter interactors make: queued for every row first
 * ([queueRead]), then [recheck] takes back what was unread before it got here, then [push] sends each row what
 * still waits. Other pushes see the queue only after the recheck. The chapter is queued even when the caller is
 * cut off, as by its screen closing, which leaves [setupJob]'s retry to send it. [serverNumbers] are those of the
 * chapters read on the entry a server's row is bound to, as a server counts its own source's.
 */
suspend fun <T> queueThenPush(
    tracks: suspend () -> List<Pair<T, Tracker>>,
    toDbTrack: (T) -> DbTrack,
    chapterNumber: Double,
    queue: DelayedTrackingStore,
    alternatives: suspend () -> List<Double>,
    stale: suspend (T, Double) -> Boolean,
    serverNumbers: (suspend (entryId: Long) -> List<Double>)? = null,
    confirm: ConfirmChapterUpdate? = null,
    recheck: suspend () -> Unit,
    setupJob: () -> Unit,
    push: suspend (tracks: List<Pair<T, Tracker>>, onFailure: () -> Unit) -> ChapterPushOutcome,
): ChapterPushOutcome {
    var lower: List<Double>? = null
    val source = HashMap<Long, List<Double>>()
    suspend fun numberFor(service: Tracker, row: DbTrack): Double? {
        val format = service.reportingFormat(row.tracking_url)
        if (service is EnhancedTracker && serverNumbers != null) {
            val numbers = source.getOrPut(row.manga_id) { serverNumbers(row.manga_id) }
            return numbers.filter(format::canReportChapter).maxOrNull()
        }
        if (format.canTrackRead(chapterNumber)) return chapterNumber
        // A batch may include chapter 45 and 46.5. An integer service may take 45, never 46.
        val others = lower ?: alternatives().also { lower = it }
        return others.filter { it < chapterNumber && format.canTrackRead(it) }.maxOrNull()
    }

    // Never hold the queue lock during the prompt. A new binding while it is open has no approval.
    val approved = if (confirm != null) {
        val candidates = tracks().mapNotNull { (track, service) ->
            val row = toDbTrack(track)
            val number = numberFor(service, row) ?: return@mapNotNull null
            if (number.toFloat() <= row.last_chapter_read.toFloat()) return@mapNotNull null
            (row.id to row.titleKey) to (service to number)
        }.toMap()
        if (candidates.isEmpty() || !confirm(candidates.values.toList())) return ChapterPushOutcome(emptyList())
        candidates
    } else {
        null
    }

    return try {
        val queued = withContext(NonCancellable) {
            queue.settled {
                val rows = tracks().filter { (track, service) ->
                    val row = toDbTrack(track)
                    val number = if (approved == null) {
                        numberFor(service, row)
                    } else {
                        approved[row.id to row.titleKey]?.second ?: return@filter false
                    }
                    if (number != null) {
                        service.queueRead(row, number, queue) { stale(track, it) }
                    }
                    true
                }
                if (rows.isNotEmpty()) recheck()
                rows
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
    stale: suspend (Double) -> Boolean,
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
        val format = reportingFormat(refreshed.tracking_url)
        // The refresh can have given the title another id, and may have moved what waits along with it
        var read = waiting
        val number = queue.settled {
            val queued = queue.waiting(id)
                ?.takeIf { it.isFor(title) || it.isFor(refreshed.titleKey) }
                ?.also { read = it }
                ?.chapter?.takeIf { it.toFloat() > reached }
            if (queued != null && (!format.canTrackRead(queued) || stale(queued))) {
                // A mapping can change while refresh is in flight. Recheck the latest read too
                // before discarding it with the higher number it was waiting behind.
                val fresh = queue.latestRead(id)?.takeIf {
                    it < queued && it.toFloat() > reached && format.canTrackRead(it) && !stale(it)
                }
                queue.lower(id, fresh)
                fresh
            } else {
                queued
            }
        }
        val pushed = if (number == null) {
            refreshed
        } else {
            pushChapterProgress(refreshed, number, read.firstRead, read.lastRead)
        }
        queue.settled {
            save(pushed)
            queue.retitle(id, title, pushed.titleKey)
            // Retire only what was sent or already present on the remote row.
            queue.removeUpTo(id, maxOf(number ?: 0.0, pushed.last_chapter_read))
        }
    }
}
