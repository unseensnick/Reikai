package tachiyomi.domain.backup.model

import exh.metadata.metadata.base.FlatMetadata
import reikai.domain.chapter.ChapterNumberOverride
import reikai.domain.chapter.ChapterTombstone
import reikai.domain.chapter.CopyMark
import reikai.domain.readinglog.UrlReadingSession
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.manga.model.CustomMangaInfo
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.track.model.Track
import kotlin.time.Instant

data class RestoredManga(
    val manga: Manga,
    val chapters: List<Chapter>,
    val categoryIds: List<Long>,
    val history: List<RestoredHistory>,
    val tracks: List<Track>,
    val excludedScanlators: List<String>,
    // RK --> adult gallery metadata and the user's custom info, written under the restored entry's id
    // (whatever id they carry here is replaced); null leaves the device's own alone
    val searchMetadata: FlatMetadata? = null,
    val customInfo: CustomMangaInfo? = null,
    // The chapter numbers the user corrected, keyed by url, which land after the chapters do.
    val chapterNumberOverrides: List<ChapterNumberOverride> = emptyList(),
    // The user's corrections to the duplicate rule, keyed by url, which land after the chapters do.
    val copyMarks: Map<String, CopyMark> = emptyMap(),
    // The reading log's sessions, keyed by url, which land after the chapters do.
    val readingSessions: List<UrlReadingSession> = emptyList(),
    // The entry's places in Manual library orders, as this device's (category id, position).
    val manualOrder: List<Pair<Long, Long>> = emptyList(),
    // A local series' removed chapters' kept reading state, keyed by url, which land after the chapters do.
    val chapterTombstones: List<ChapterTombstone> = emptyList(),
    // Whether a series already in the library keeps its own categories and Manual order places.
    val keepLibraryCategories: Boolean = false,
    // RK <--
)

data class RestoredHistory(
    val chapterUrl: String,
    val readAt: Instant?,
    val readDuration: Long,
)
