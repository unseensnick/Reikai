package reikai.domain.manga

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.domain.track.model.toDbTrack
import eu.kanade.domain.track.store.DelayedTrackingStore
import eu.kanade.tachiyomi.data.track.EnhancedTracker
import eu.kanade.tachiyomi.data.track.TrackerManager
import kotlinx.coroutines.CoroutineScope
import mihon.core.metro.AppCoroutineScope
import reikai.domain.track.TrackedChapterNumber
import reikai.domain.track.launchTakeBack
import reikai.domain.track.lowerTakenBack
import reikai.domain.track.serverNumbers
import reikai.domain.track.takeBackUnreadSince
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.chapter.repository.ChapterRepository
import tachiyomi.domain.manga.interactor.GetManga
import tachiyomi.domain.track.model.Track

/**
 * Takes back the progress still waiting to reach a manga's trackers once the chapters it stands for are marked
 * unread. Novels do it in `PushNovelUnread`; both decide by [lowerTakenBack]. On the app's lifetime, since
 * the screen may be closed before it is done.
 */
@Inject
@SingleIn(AppScope::class)
class DropUnreadProgress(
    @AppCoroutineScope private val scope: CoroutineScope,
    private val getTracks: GetTracksInGroup,
    private val getManga: GetManga,
    // Not GetChaptersByMangaId, which answers a failed read with no chapters
    private val chapterRepository: ChapterRepository,
    private val trackedChapterNumber: TrackedChapterNumber,
    private val trackerManager: TrackerManager,
    private val delayedTrackingStore: DelayedTrackingStore,
) {

    /** [unread]: the chapters just marked unread that had been read. */
    fun launch(unread: List<Chapter>) {
        if (unread.isEmpty()) return
        delayedTrackingStore.launchTakeBack(scope, takeBack = { takeBack(unread) })
    }

    /** Takes back those of [read], just queued for a push, that were marked unread before they got there. */
    suspend fun recheck(read: List<Chapter>) = withIOContext {
        takeBackUnreadSince(
            read,
            stored = { chapterRepository.getChaptersByMangaIds(read.map { it.mangaId }.distinct()).values.flatten() },
            id = Chapter::id,
            isRead = Chapter::read,
            takeBack = ::takeBack,
        )
    }

    internal suspend fun sourceNumbers(owner: Long, read: List<Chapter>): List<Double> =
        chapterRepository.getChapterByMangaId(owner).serverNumbers(read.mapTo(hashSetOf()) { it.id })

    internal suspend fun alternatives(read: List<Chapter>): List<Double> =
        if (read.size > 1) trackedChapterNumber.ofManga(read) else emptyList()

    internal suspend fun stale(track: Track, queued: Double): Boolean = trackedChapterNumber.staleManga(
        reachOf(track),
        queued,
        trackerManager.get(track.trackerId) is EnhancedTracker,
    )

    private suspend fun takeBack(unread: List<Chapter>) {
        unread.map { it.mangaId }.distinct().flatMap { getTracks.await(it) }.distinctBy { it.id }.forEach { track ->
            val reach = reachOf(track)
            delayedTrackingStore.lowerTakenBack(
                track.toDbTrack(),
                unread = { trackedChapterNumber.ofManga(unread.filter { it.mangaId in reach }) },
                stillRead = { row ->
                    val read = (reach + libraryReachOf(row)).distinct()
                        .flatMap { chapterRepository.getChapterByMangaId(it) }.filter { it.read }
                    trackedChapterNumber.ofManga(read)
                },
            )
        }
    }

    // A server's chapter numbers belong to the source it serves, as in TrackChapter
    private suspend fun reachOf(track: Track): List<Long> =
        if (trackerManager.get(track.trackerId) is EnhancedTracker) {
            listOf(track.mangaId)
        } else {
            getTracks.groupIds(track.mangaId)
        }

    /** What row [id] counts, unless its manga has left the library, as one a migration replaced has. */
    private suspend fun libraryReachOf(id: Long): List<Long> {
        val track = getTracks.awaitOne(id) ?: return emptyList()
        return if (getManga.awaitAll(listOf(track.mangaId)).any { it.favorite }) reachOf(track) else emptyList()
    }
}
