package reikai.domain.novel.track

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.data.track.TrackerManager
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import logcat.LogPriority
import mihon.core.metro.AppCoroutineScope
import reikai.domain.novel.NovelChapterRepository
import reikai.domain.novel.interactor.GetNovelTracks
import reikai.domain.novel.interactor.UpsertNovelTrack
import reikai.domain.novel.model.NovelChapter
import reikai.domain.novel.model.NovelTrack
import reikai.domain.track.TrackRowLock
import reikai.domain.track.TrackedChapterNumber
import reikai.domain.track.lowerTakenBack
import tachiyomi.core.common.util.system.logcat

/**
 * Takes back the progress still waiting to reach a novel's trackers when the chapters just marked unread cover
 * it ([lowerTakenBack]), and tells the trackers that move back on unread ([UnreadPushTracker]). Off the mark
 * itself, which a screen waits on, and on the app's lifetime rather than the screen's, so leaving it does not
 * cut the site write short.
 */
@Inject
@SingleIn(AppScope::class)
class PushNovelUnread(
    @AppCoroutineScope private val scope: CoroutineScope,
    private val getNovelTracks: GetNovelTracks,
    private val novelChapterRepository: NovelChapterRepository,
    private val trackedChapterNumber: TrackedChapterNumber,
    private val trackerManager: TrackerManager,
    private val upsertNovelTrack: UpsertNovelTrack,
    private val delayedTrackingStore: NovelDelayedTrackingStore,
) {

    // A site write that fails is expected, so it is logged and never crashes a debug build.
    private val logFailure = CoroutineExceptionHandler { _, e -> logcat(LogPriority.WARN, e) }

    /** One call per track, however many merged sources the unread spans. */
    fun launch(unread: List<NovelChapter>) {
        if (unread.isEmpty()) return
        scope.launch(logFailure) {
            tracksFor(unread).forEach { (track, reached) ->
                TrackRowLock.around(track.toDbTrack()) {
                    delayedTrackingStore.lowerTakenBack(
                        track.id,
                        unread = { trackedChapterNumber.ofNovels(reached) },
                        stillRead = {
                            val read = getNovelTracks.groupIds(track.novelId)
                                .flatMap { novelChapterRepository.getByNovelId(it) }.filter { it.read }
                            trackedChapterNumber.ofNovels(read)
                        },
                    )
                }
                val tracker = trackerManager.get(track.trackerId)
                if (tracker !is UnreadPushTracker || !tracker.isLoggedIn) return@forEach
                try {
                    val _ = TrackRowLock.onStoredRow(
                        track.toDbTrack(),
                        reread = { getNovelTracks.awaitOne(it)?.toDbTrack() },
                    ) { row ->
                        val moved = tracker.pushUnread(row, reached)?.toNovelTrack(idRequired = true)
                        if (moved != null) {
                            val _ = upsertNovelTrack.await(moved)
                        }
                    }
                } catch (e: Exception) {
                    logcat(LogPriority.WARN, e) { "Could not move ${tracker.name} back for unread chapters" }
                }
            }
        }
    }

    /** Each track with the unread chapters it reaches: its group's, or only its own source's with sharing off. */
    internal suspend fun tracksFor(unread: List<NovelChapter>): List<Pair<NovelTrack, List<NovelChapter>>> =
        unread.map { it.novelId }.distinct().flatMap { getNovelTracks.awaitGroup(it) }.distinctBy { it.id }
            .map { track ->
                val reach = getNovelTracks.groupIds(track.novelId).toSet()
                track to unread.filter { it.novelId in reach }
            }
}
