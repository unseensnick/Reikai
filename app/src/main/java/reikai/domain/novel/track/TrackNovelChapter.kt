package reikai.domain.novel.track

import android.content.Context
import dev.zacsweers.metro.Inject
import eu.kanade.tachiyomi.data.track.EnhancedTracker
import eu.kanade.tachiyomi.data.track.Tracker
import eu.kanade.tachiyomi.data.track.TrackerManager
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import reikai.domain.novel.interactor.GetNovelTracks
import reikai.domain.novel.interactor.UpsertNovelTrack
import reikai.domain.novel.model.NovelChapter
import reikai.domain.novel.model.NovelTrack
import reikai.domain.track.ChapterPushOutcome
import reikai.domain.track.ConfirmChapterUpdate
import reikai.domain.track.pushToStoredRow
import reikai.domain.track.queueThenPush
import reikai.domain.track.signedIn

/**
 * Novel twin of [eu.kanade.domain.track.interactor.TrackChapter], pinned by the [pushToStoredRow]
 * kernel both call: pushes a freshly read chapter number to every bound, logged-in tracker that is
 * behind, persisting to `novel_tracks`. It waits in [NovelDelayedTrackingStore] until it lands, and a failure
 * leaves it to [NovelDelayedTrackingUpdateWorker] to retry when online. Merge-aware via [GetNovelTracks.awaitGroup]:
 * a track bound on one source of a merged novel still advances when a sibling source's chapter is read,
 * since the reader keys on the chapter's own novel id, which differs across the group.
 */
@Inject
class TrackNovelChapter(
    private val getNovelTracks: GetNovelTracks,
    private val trackerManager: TrackerManager,
    private val upsertNovelTrack: UpsertNovelTrack,
    private val delayedTrackingStore: NovelDelayedTrackingStore,
    private val pushNovelUnread: PushNovelUnread,
) {

    /** [read]: the chapters marked, asked for again once queued, since one can be unread before it gets here. */
    suspend fun await(
        context: Context,
        novelId: Long,
        chapterNumber: Double,
        read: List<NovelChapter>,
        setupJobOnFailure: Boolean = true,
        confirm: ConfirmChapterUpdate? = null,
        finishedInReader: Boolean = false,
    ): ChapterPushOutcome = queueThenPush(
        { trackerManager.signedInNovels(getNovelTracks.awaitGroup(novelId)) },
        { it.toDbTrack() },
        chapterNumber,
        delayedTrackingStore,
        alternatives = { pushNovelUnread.alternatives(read) },
        stale = pushNovelUnread::stale,
        recheck = { pushNovelUnread.recheck(read) },
        setupJob = { if (setupJobOnFailure) NovelDelayedTrackingUpdateWorker.setupTask(context) },
        confirm = confirm,
        finishedInReader = finishedInReader,
        push = ::push,
    )

    /** The delayed-tracking drain's push, of the queued row alone, as `TrackChapter.retry` does. */
    suspend fun retry(track: NovelTrack): ChapterPushOutcome =
        push(trackerManager.signedInNovels(listOf(track))) {}

    private suspend fun push(tracks: List<Pair<NovelTrack, Tracker>>, onFailure: () -> Unit): ChapterPushOutcome {
        return coroutineScope {
            tracks.map { (track, service) ->
                async {
                    service to runCatching {
                        try {
                            service.pushToStoredRow(
                                track = track.toDbTrack(),
                                queue = delayedTrackingStore,
                                stale = { pushNovelUnread.stale(track, it) },
                                reread = { id -> getNovelTracks.awaitOne(id)?.toDbTrack() },
                                save = { val _ = upsertNovelTrack.await(it.toNovelTrack(idRequired = true)!!) },
                            )
                        } catch (e: Exception) {
                            onFailure()
                            throw e
                        }
                    }
                }
            }
                .awaitAll()
                .let(ChapterPushOutcome::of)
        }
    }
}

// A restored novel id can coincide with a manga id. Source-bound trackers look up that manga's credentials.
internal fun TrackerManager.signedInNovels(tracks: List<NovelTrack>): List<Pair<NovelTrack, Tracker>> =
    signedIn(tracks, NovelTrack::trackerId).filterNot { (_, tracker) -> tracker is EnhancedTracker }
