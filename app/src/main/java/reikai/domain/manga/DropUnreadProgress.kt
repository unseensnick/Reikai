package reikai.domain.manga

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.domain.track.store.DelayedTrackingStore
import eu.kanade.tachiyomi.data.track.EnhancedTracker
import eu.kanade.tachiyomi.data.track.TrackerManager
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import logcat.LogPriority
import mihon.core.metro.AppCoroutineScope
import reikai.domain.track.TrackedChapterNumber
import reikai.domain.track.lowerTakenBack
import reikai.domain.track.takeBackUnreadSince
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.chapter.repository.ChapterRepository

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
    // Not GetChaptersByMangaId, which answers a failed read with no chapters
    private val chapterRepository: ChapterRepository,
    private val trackedChapterNumber: TrackedChapterNumber,
    private val trackerManager: TrackerManager,
    private val delayedTrackingStore: DelayedTrackingStore,
) {

    private val logFailure = CoroutineExceptionHandler { _, e -> logcat(LogPriority.WARN, e) }

    /** [unread]: the chapters just marked unread that had been read. */
    fun launch(unread: List<Chapter>) {
        if (unread.isEmpty()) return
        scope.launch(logFailure) { takeBack(unread) }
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

    private suspend fun takeBack(unread: List<Chapter>) {
        unread.map { it.mangaId }.distinct().flatMap { getTracks.await(it) }.distinctBy { it.id }.forEach { track ->
            // A server's chapter numbers belong to the source it serves, as in TrackChapter
            val reach = if (trackerManager.get(track.trackerId) is EnhancedTracker) {
                listOf(track.mangaId)
            } else {
                getTracks.groupIds(track.mangaId)
            }
            delayedTrackingStore.lowerTakenBack(
                track.id,
                unread = { trackedChapterNumber.ofManga(unread.filter { it.mangaId in reach }) },
                stillRead = {
                    val read = reach.flatMap { chapterRepository.getChapterByMangaId(it) }.filter { it.read }
                    trackedChapterNumber.ofManga(read)
                },
            )
        }
    }
}
