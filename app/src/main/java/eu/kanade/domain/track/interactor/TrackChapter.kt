package eu.kanade.domain.track.interactor

import android.content.Context
import dev.zacsweers.metro.Inject
import eu.kanade.domain.track.model.toDbTrack
import eu.kanade.domain.track.model.toDomainTrack
import eu.kanade.domain.track.service.DelayedTrackingUpdateWorker
import eu.kanade.domain.track.store.DelayedTrackingStore
import eu.kanade.tachiyomi.data.track.EnhancedTracker
import eu.kanade.tachiyomi.data.track.Tracker
import eu.kanade.tachiyomi.data.track.TrackerManager
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import reikai.domain.manga.DropUnreadProgress
import reikai.domain.manga.GetTracksInGroup
import reikai.domain.track.ChapterPushOutcome
import reikai.domain.track.ConfirmChapterUpdate
import reikai.domain.track.pushToStoredRow
import reikai.domain.track.queueThenPush
import reikai.domain.track.signedIn
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.track.interactor.UpsertTrack
import tachiyomi.domain.track.model.Track

@Inject
class TrackChapter(
    // RK --> the reader keys on the chapter's own manga, which differs across a merged group, so the
    // group's tracks are read as one; the "is this tracker behind?" guard below would otherwise see a
    // sibling's stale row and push the remote service backwards.
    private val getTracks: GetTracksInGroup,
    // RK <--
    private val trackerManager: TrackerManager,
    private val upsertTrack: UpsertTrack,
    private val delayedTrackingStore: DelayedTrackingStore,
    private val dropUnreadProgress: DropUnreadProgress, // RK
) {

    // RK --> returns the trackers the push failed at, so the mark-read toast can name them. [read] are the chapters
    // marked, asked for again once queued, since one can be unread before it gets here
    suspend fun await(
        context: Context,
        mangaId: Long,
        chapterNumber: Double,
        read: List<Chapter>,
        setupJobOnFailure: Boolean = true,
        confirm: ConfirmChapterUpdate? = null,
    ): ChapterPushOutcome = queueThenPush(
        {
            // A server's chapter numbers belong to the source it serves, so a group row a server tracker holds on
            // a source nothing was read on never takes the number read here
            val sources = read.mapTo(hashSetOf()) { it.mangaId }.ifEmpty { setOf(mangaId) }
            trackerManager.signedIn(getTracks.await(mangaId), Track::trackerId)
                .filterNot { (track, service) -> service is EnhancedTracker && track.mangaId !in sources }
        },
        { it.toDbTrack() },
        chapterNumber,
        delayedTrackingStore,
        alternatives = { dropUnreadProgress.alternatives(read) },
        stale = dropUnreadProgress::stale,
        serverNumbers = if (read.isEmpty()) {
            null
        } else {
            { source -> dropUnreadProgress.sourceNumbers(source, read) }
        },
        recheck = { dropUnreadProgress.recheck(read) },
        setupJob = { if (setupJobOnFailure) DelayedTrackingUpdateWorker.setupTask(context) },
        confirm = confirm,
        push = ::push,
    )

    // The delayed-tracking drain's push, of the queued row alone. The queue keeps the number read but
    // not which source of a merged series it was read on, so no other row can be judged against it: a
    // server tracker on that row's source would take a sibling source's numbering. Upstream retried every
    // tracker of the row's entry.
    suspend fun retry(track: Track): ChapterPushOutcome =
        push(trackerManager.signedIn(listOf(track), Track::trackerId)) {}
    // RK <--

    private suspend fun push(tracks: List<Pair<Track, Tracker>>, onFailure: () -> Unit): ChapterPushOutcome { // RK
        return coroutineScope {
            tracks.map { (track, service) ->
                // RK: whether the row is behind is judged in pushToStoredRow
                // RK: each result keyed by its tracker, for ChapterPushOutcome
                async {
                    service to runCatching {
                        try {
                            // RK --> pushed through the shared kernels, which keep the status and start date
                            // the tracker's update wrote, where upstream saved the row it sent, start the
                            // series on a first push of any chapter, where upstream needs 1, never move the
                            // refreshed service back, where upstream sends any chapter, and send only what
                            // still waits by then
                            service.pushToStoredRow(
                                track = track.toDbTrack(),
                                queue = delayedTrackingStore,
                                stale = { dropUnreadProgress.stale(track, it) },
                                reread = { id -> getTracks.awaitOne(id)?.toDbTrack() },
                                save = { upsertTrack.await(it.toDomainTrack(idRequired = true)!!) },
                            )
                            // RK <--
                        } catch (e: Exception) {
                            onFailure() // RK
                            throw e
                        }
                    }
                }
            }
                .awaitAll()
                .let(ChapterPushOutcome::of) // RK: logs the failures as upstream's forEach did
        }
    }
}
