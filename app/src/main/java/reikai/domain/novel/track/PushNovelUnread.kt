package reikai.domain.novel.track

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.data.track.TrackerManager
import kotlinx.coroutines.CoroutineScope
import logcat.LogPriority
import mihon.core.metro.AppCoroutineScope
import reikai.domain.novel.NovelChapterRepository
import reikai.domain.novel.NovelRepository
import reikai.domain.novel.interactor.GetNovelTracks
import reikai.domain.novel.interactor.UpsertNovelTrack
import reikai.domain.novel.model.NovelChapter
import reikai.domain.novel.model.NovelTrack
import reikai.domain.track.TrackRowLock
import reikai.domain.track.TrackedChapterNumber
import reikai.domain.track.launchTakeBack
import reikai.domain.track.lowerTakenBack
import reikai.domain.track.takeBackUnreadSince
import tachiyomi.core.common.util.lang.withIOContext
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
    private val novelRepository: NovelRepository,
    private val trackedChapterNumber: TrackedChapterNumber,
    private val trackerManager: TrackerManager,
    private val upsertNovelTrack: UpsertNovelTrack,
    private val delayedTrackingStore: NovelDelayedTrackingStore,
) {

    /** One call per track, however many merged sources the unread spans. */
    fun launch(unread: List<NovelChapter>) {
        if (unread.isEmpty()) return
        // Every queue first: a site write can be slow, and a push of the next track must not get ahead
        delayedTrackingStore.launchTakeBack(
            scope,
            takeBack = { takeBack(unread) },
            afterwards = { moveSitesBack(unread) },
        )
    }

    private suspend fun moveSitesBack(unread: List<NovelChapter>) {
        tracksFor(unread).forEach { (track, reached) ->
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

    /** Takes back those of [read], just queued for a push, that were marked unread before they got there. */
    suspend fun recheck(read: List<NovelChapter>) = withIOContext {
        takeBackUnreadSince(
            read,
            stored = { novelChapterRepository.getByNovelIds(read.map { it.novelId }.distinct()).values.flatten() },
            id = NovelChapter::id,
            isRead = NovelChapter::read,
            takeBack = ::takeBack,
        )
    }

    internal suspend fun alternatives(read: List<NovelChapter>): List<Double> =
        if (read.size > 1) trackedChapterNumber.ofNovels(read) else emptyList()

    internal suspend fun stale(track: NovelTrack, queued: Double): Boolean =
        trackedChapterNumber.staleNovel(getNovelTracks.groupIds(track.novelId), queued)

    private suspend fun takeBack(unread: List<NovelChapter>) = tracksFor(unread).forEach { (track, reached) ->
        delayedTrackingStore.lowerTakenBack(
            track.toDbTrack(),
            trackerManager.get(track.trackerId) ?: return@forEach,
            coverage = reached.asSequence().map { it.match.coverage },
            unread = { trackedChapterNumber.ofNovels(reached, beforeUnread = true) },
            stillRead = { row ->
                val owners = (getNovelTracks.groupIds(track.novelId) + libraryReachOf(row)).distinct()
                val read = novelChapterRepository.getByNovelIds(owners).values.flatten().filter { it.read }
                trackedChapterNumber.ofNovels(read)
            },
        )
    }

    /** What row [id] counts, unless its novel has left the library, as one a migration replaced has. */
    private suspend fun libraryReachOf(id: Long): List<Long> {
        val novelId = getNovelTracks.awaitOne(id)?.novelId ?: return emptyList()
        return if (novelRepository.getByIds(listOf(novelId)).any { it.favorite }) {
            getNovelTracks.groupIds(novelId)
        } else {
            emptyList()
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
