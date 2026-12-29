package eu.kanade.domain.track.interactor

import dev.zacsweers.metro.Inject
import eu.kanade.domain.track.model.toDbTrack
import eu.kanade.domain.track.model.toDomainTrack
import eu.kanade.tachiyomi.data.track.EnhancedTracker
import eu.kanade.tachiyomi.data.track.Tracker
import logcat.LogPriority
import reikai.domain.chapter.trackingNumbers
import reikai.domain.track.canReportChapter
import reikai.domain.track.highestStillRead
import reikai.domain.track.reportingFormat
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.chapter.interactor.GetChaptersByMangaId
import tachiyomi.domain.chapter.interactor.UpdateChapter
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.chapter.model.ChapterUpdate
import tachiyomi.domain.track.interactor.UpsertTrack
import tachiyomi.domain.track.model.Track

@Inject
class SyncChapterProgressWithTrack(
    private val updateChapter: UpdateChapter,
    private val upsertTrack: UpsertTrack,
    private val getChaptersByMangaId: GetChaptersByMangaId,
) {

    suspend fun await(
        mangaId: Long,
        remoteTrack: Track,
        tracker: Tracker,
        // RK: only a new bind can backfill. Even a refresh from zero can follow a declined prompt.
        previousProgress: Double? = null,
    ) {
        if (tracker !is EnhancedTracker) {
            return
        }

        // RK --> enhanced services count their own source. A high-water mark proves neither that a
        // skipped chapter was read nor which of two copies earned the progress.
        val chapters = getChaptersByMangaId.await(mangaId)
        val numbers = chapters.trackingNumbers(Chapter::name, Chapter::chapterNumber, Chapter::match, Chapter::read)
        val format = tracker.reportingFormat(remoteTrack.remoteUrl)
        val highest = highestStillRead(
            chapters.indices,
            { chapters[it].read && format.canReportChapter(numbers[it]) },
            { numbers[it] },
        )?.let(numbers::get) ?: 0.0
        val remote = remoteTrack.lastChapterRead
        val target = if (remote > (previousProgress ?: 0.0) && remote > highest && format.canReportChapter(remote)) {
            chapters.indices.singleOrNull { numbers[it] == remote || chapters[it].chapterNumber == remote }
                ?.takeIf { numbers[it] == remote }
                ?.let(chapters::get)
                ?.takeIf {
                    !it.read && !it.match.explicitUnread && it.lastPageRead == 0 &&
                        it.match.coverage == null && it.chapterNumber == remote
                }
        } else {
            null
        }
        val chapterUpdates = listOfNotNull(target?.let { ChapterUpdate(it.id) { read = true } })
        // RK <--

        try {
            // RK --> RefreshTracks already saved the server answer. Advancing even the local tracker
            // row here would swallow the question before the reader could agree to send progress.
            if (previousProgress == null && highest > 0 && highest > remote) {
                val updatedTrack = remoteTrack.copy(lastChapterRead = highest).toDbTrack()
                val _ = tracker.update(updatedTrack)
                upsertTrack.await(updatedTrack.toDomainTrack(idRequired = false)!!)
            }
            // RK <--
            updateChapter.awaitAll(chapterUpdates)
        } catch (e: Throwable) {
            logcat(LogPriority.WARN, e)
        }
    }
}
