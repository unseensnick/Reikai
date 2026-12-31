package reikai.data.novel

import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.TimeZoneContext
import kotlinx.datetime.toLocalDateTime
import reikai.domain.library.ChapterDates
import reikai.domain.library.ReleaseInterval
import reikai.domain.novel.NovelChapterRepository
import reikai.domain.novel.NovelRepository
import reikai.domain.novel.model.Novel
import reikai.domain.novel.model.NovelChapter
import reikai.domain.novel.model.NovelUpdate
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * Predicts when [novel] is next due from its [chapters], less any group the reader hides, and stores it: the
 * novel side of manga's `UpdateManga.awaitUpdateFetchInterval`. An interval the user set is kept, and then
 * [chapters] is never read; no [window] means today's. [foundRelease] is whether the sync that led here found
 * new chapters.
 */
suspend fun updateNovelFetchInterval(
    novel: Novel,
    chapters: suspend () -> List<NovelChapter>,
    novelRepository: NovelRepository,
    window: ClosedRange<LocalDate>? = null,
    zone: TimeZone = TimeZoneContext.System.currentTimeZone(),
    now: LocalDateTime = Clock.System.now().toLocalDateTime(zone),
    foundRelease: Boolean = false,
) {
    val _ = novelRepository.update(novelFetchInterval(novel, chapters, window, zone, now, foundRelease))
}

/**
 * The update [updateNovelFetchInterval] stores: twin of `FetchInterval.withFetchInterval`, pinned by
 * ReleasePredictionConformanceTest.
 */
suspend fun novelFetchInterval(
    novel: Novel,
    chapters: suspend () -> List<NovelChapter>,
    window: ClosedRange<LocalDate>? = null,
    zone: TimeZone = TimeZoneContext.System.currentTimeZone(),
    now: LocalDateTime = Clock.System.now().toLocalDateTime(zone),
    foundRelease: Boolean = false,
): NovelUpdate {
    val currentWindow = ReleaseInterval.windowOrToday(window, now.date)
    val (interval, nextUpdate) = ReleaseInterval.predict(
        novel.fetchInterval,
        novel.nextUpdate,
        novel.lastUpdate,
        now,
        zone,
        currentWindow,
        foundRelease,
    ) {
        chapters().let { all -> ChapterDates(all.map { it.dateUpload }, all.map { it.dateFetch }) }
    }
    return NovelUpdate(novel.id) {
        this.nextUpdate = nextUpdate
        fetchInterval = interval
    }
}

/**
 * Manga's sync-time prediction rule, run once after a whole-novel sync. [novel] is the snapshot from
 * before the sync, whose `lastUpdate` the prediction counts from. As manga's sync, an unchanged list
 * still moves a prediction that was forced, never made, or has fallen behind [window]. [foundRelease]
 * is the sync's, any page of a walk counting.
 */
suspend fun predictNovelFetchInterval(
    novel: Novel,
    listChanged: Boolean,
    foundRelease: Boolean,
    manualFetch: Boolean,
    novelChapterRepository: NovelChapterRepository,
    novelRepository: NovelRepository,
    window: ClosedRange<LocalDate>? = null,
) {
    if (listChanged || ReleaseInterval.needsPrediction(manualFetch, novel.fetchInterval, novel.nextUpdate, window)) {
        updateNovelFetchInterval(
            novel,
            { novelChapterRepository.getByNovelId(novel.id, applyScanlatorFilter = true) },
            novelRepository,
            window,
            foundRelease = foundRelease,
        )
    }
}

/**
 * When this novel is next due, or null once it is completed: twin of `Manga.expectedNextUpdate`, pinned by
 * EntryUpdateTwinsConformanceTest.
 */
fun Novel.expectedNextUpdate(): LocalDate? =
    nextUpdate?.takeIf { status != NovelStatusCode.COMPLETED.toLong() }
