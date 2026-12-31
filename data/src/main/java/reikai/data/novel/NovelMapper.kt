package reikai.data.novel

import eu.kanade.tachiyomi.source.model.UpdateStrategy
import kotlinx.datetime.LocalDate
import reikai.data.chapter.mapChapterMatch
import reikai.data.entry.mapChapterDetails
import reikai.data.entry.mapSourceDetails
import reikai.domain.chapter.chapterGroups
import reikai.domain.entry.isLocked
import reikai.domain.novel.model.LibraryNovel
import reikai.domain.novel.model.Novel
import reikai.domain.novel.model.NovelChapter
import reikai.domain.novel.model.NovelCover
import reikai.domain.novel.model.NovelHistoryWithRelations
import reikai.domain.novel.model.NovelUpdateWithRelations
import reikai.domain.novel.model.NovelWithChapterCount
import tachiyomi.domain.chapter.model.ChapterStats
import tachiyomi.domain.chapter.model.ChapterThumbnail
import tachiyomi.domain.chapter.model.ContentAccess
import tachiyomi.domain.manga.model.ContentRating
import tachiyomi.domain.manga.model.ExternalLink
import tachiyomi.domain.manga.model.ExtraInfo
import tachiyomi.domain.manga.model.MangaRating
import tachiyomi.domain.manga.model.MangaStats
import tachiyomi.domain.manga.model.MangaTracker
import kotlin.time.Instant

/**
 * Mappers from the generated SQLDelight row types to the domain models. SQLDelight invokes these
 * as the `mapper:` argument; the parameter order must match the column order declared in the
 * `.sq` file. The `genre`, `update_strategy` and date columns arrive already typed via the registered
 * column adapters, so no conversion happens here.
 */

fun mapNovel(
    id: Long,
    source: String,
    url: String,
    title: String,
    author: String?,
    artist: String?,
    description: String?,
    genre: List<String>?,
    status: Long,
    thumbnailUrl: String?,
    lastUpdate: Instant?,
    initialized: Boolean,
    chapterFlags: Long,
    updateStrategy: UpdateStrategy,
    coverLastModified: Instant?,
    totalPages: Long,
    notes: String,
    viewerFlags: Long,
    nextUpdate: LocalDate?,
    calculateInterval: Long,
    favoriteAt: Instant?,
    remoteAltTitles: List<String>,
    remoteBanner: String?,
    remoteLanguage: String?,
    remoteOriginalLanguage: String?,
    remoteContentRating: ContentRating?,
    remoteRating: MangaRating?,
    remoteReadingMode: Long?,
    remoteExternalLinks: List<ExternalLink>,
    remoteExtraInfo: List<ExtraInfo>,
    remoteTrackers: Map<MangaTracker, String>,
    remoteStats: MangaStats,
): Novel = Novel(
    id = id,
    source = source,
    url = url,
    title = title,
    author = author,
    artist = artist,
    description = description,
    genre = genre,
    status = status,
    thumbnailUrl = thumbnailUrl,
    favoriteAt = favoriteAt,
    lastUpdate = lastUpdate,
    initialized = initialized,
    chapterFlags = chapterFlags,
    updateStrategy = updateStrategy,
    coverLastModified = coverLastModified,
    totalPages = totalPages,
    notes = notes,
    viewerFlags = viewerFlags,
    nextUpdate = nextUpdate,
    fetchInterval = calculateInterval.toInt(),
    details = mapSourceDetails(
        remoteAltTitles,
        remoteBanner,
        remoteLanguage,
        remoteOriginalLanguage,
        remoteContentRating,
        remoteRating,
        remoteReadingMode,
        remoteExternalLinks,
        remoteExtraInfo,
        remoteTrackers,
        remoteStats,
    ),
)

/**
 * Maps a `novelLibraryView` row to [LibraryNovel]. The leading args are the `novels` columns (same
 * order as [mapNovel]); the trailing 7 are the view's aggregates. `sum(...)` columns arrive as
 * `Double` (SQLDelight bypasses the Boolean adapter for aggregates), so they are narrowed to `Long`.
 * The download count is not in the view: NovelLibraryRows fills it from NovelDownloadCache (disk), so any
 * other reader of the view sees 0.
 */
fun mapLibraryNovel(
    id: Long,
    source: String,
    url: String,
    title: String,
    author: String?,
    artist: String?,
    description: String?,
    genre: List<String>?,
    status: Long,
    thumbnailUrl: String?,
    lastUpdate: Instant?,
    initialized: Boolean,
    chapterFlags: Long,
    updateStrategy: UpdateStrategy,
    coverLastModified: Instant?,
    totalPages: Long,
    notes: String,
    viewerFlags: Long,
    nextUpdate: LocalDate?,
    calculateInterval: Long,
    favoriteAt: Instant?,
    remoteAltTitles: List<String>,
    remoteBanner: String?,
    remoteLanguage: String?,
    remoteOriginalLanguage: String?,
    remoteContentRating: ContentRating?,
    remoteRating: MangaRating?,
    remoteReadingMode: Long?,
    remoteExternalLinks: List<ExternalLink>,
    remoteExtraInfo: List<ExtraInfo>,
    remoteTrackers: Map<MangaTracker, String>,
    remoteStats: MangaStats,
    totalCount: Long,
    readCount: Double,
    latestUpload: Instant?,
    chapterFetchedAt: Instant?,
    lastRead: Instant?,
    bookmarkCount: Double,
    categories: String,
): LibraryNovel = LibraryNovel(
    novel = mapNovel(
        id,
        source,
        url,
        title,
        author,
        artist,
        description,
        genre,
        status,
        thumbnailUrl,
        lastUpdate,
        initialized,
        chapterFlags,
        updateStrategy,
        coverLastModified,
        totalPages,
        notes,
        viewerFlags,
        nextUpdate,
        calculateInterval,
        favoriteAt,
        remoteAltTitles,
        remoteBanner,
        remoteLanguage,
        remoteOriginalLanguage,
        remoteContentRating,
        remoteRating,
        remoteReadingMode,
        remoteExternalLinks,
        remoteExtraInfo,
        remoteTrackers,
        remoteStats,
    ),
    categories = categories.split(",").map { it.toLong() },
    totalChapters = totalCount,
    readCount = readCount.toLong(),
    bookmarkCount = bookmarkCount.toLong(),
    // NovelLibraryRows fills this from NovelDownloadCache
    downloadCount = 0,
    latestUpload = latestUpload,
    chapterFetchedAt = chapterFetchedAt,
    lastRead = lastRead,
)

/**
 * Maps a `getDuplicateLibraryNovel` row to [NovelWithChapterCount]. The leading args are the
 * `novels` columns (same order as [mapNovel]); the trailing arg is the joined chapter count.
 */
fun mapNovelWithChapterCount(
    id: Long,
    source: String,
    url: String,
    title: String,
    author: String?,
    artist: String?,
    description: String?,
    genre: List<String>?,
    status: Long,
    thumbnailUrl: String?,
    lastUpdate: Instant?,
    initialized: Boolean,
    chapterFlags: Long,
    updateStrategy: UpdateStrategy,
    coverLastModified: Instant?,
    totalPages: Long,
    notes: String,
    viewerFlags: Long,
    nextUpdate: LocalDate?,
    calculateInterval: Long,
    favoriteAt: Instant?,
    remoteAltTitles: List<String>,
    remoteBanner: String?,
    remoteLanguage: String?,
    remoteOriginalLanguage: String?,
    remoteContentRating: ContentRating?,
    remoteRating: MangaRating?,
    remoteReadingMode: Long?,
    remoteExternalLinks: List<ExternalLink>,
    remoteExtraInfo: List<ExtraInfo>,
    remoteTrackers: Map<MangaTracker, String>,
    remoteStats: MangaStats,
    chapterCount: Long,
): NovelWithChapterCount = NovelWithChapterCount(
    novel = mapNovel(
        id,
        source,
        url,
        title,
        author,
        artist,
        description,
        genre,
        status,
        thumbnailUrl,
        lastUpdate,
        initialized,
        chapterFlags,
        updateStrategy,
        coverLastModified,
        totalPages,
        notes,
        viewerFlags,
        nextUpdate,
        calculateInterval,
        favoriteAt,
        remoteAltTitles,
        remoteBanner,
        remoteLanguage,
        remoteOriginalLanguage,
        remoteContentRating,
        remoteRating,
        remoteReadingMode,
        remoteExternalLinks,
        remoteExtraInfo,
        remoteTrackers,
        remoteStats,
    ),
    chapterCount = chapterCount,
)

/**
 * Maps a `novelUpdatesView` row to [NovelUpdateWithRelations]. Param order matches the view's SELECT.
 * The feed sorts/groups/filters on `dateFetch` (date_upload is unreliable for LN sources).
 */
fun mapNovelUpdate(
    novelId: Long,
    novelTitle: String,
    chapterId: Long,
    chapterName: String,
    chapterUrl: String,
    read: Boolean,
    bookmark: Boolean,
    lastTextProgress: Long,
    source: String,
    favorite: Boolean,
    thumbnailUrl: String?,
    coverLastModified: Instant?,
    dateFetch: Instant,
    novelUrl: String,
    contentAccess: Int,
    unlockAt: Instant?,
): NovelUpdateWithRelations = NovelUpdateWithRelations(
    novelId = novelId,
    novelTitle = novelTitle,
    chapterId = chapterId,
    chapterName = chapterName,
    chapterUrl = chapterUrl,
    read = read,
    bookmark = bookmark,
    lastTextProgress = lastTextProgress,
    source = source,
    dateFetch = dateFetch,
    novelUrl = novelUrl,
    locked = ContentAccess.of(contentAccess, unlockAt).isLocked(),
    coverData = NovelCover(
        url = thumbnailUrl,
        sourceId = source,
        isNovelFavorite = favorite,
        lastModified = coverLastModified,
        novelId = novelId,
    ),
)

/**
 * Maps a `novelHistoryView` row to [NovelHistoryWithRelations]. Param order matches the `novelHistory`
 * / `getLatestNovelHistory` SELECT.
 */
fun mapNovelHistoryWithRelations(
    id: Long,
    novelId: Long,
    chapterId: Long,
    title: String,
    thumbnailUrl: String?,
    source: String,
    favorite: Boolean,
    coverLastModified: Instant?,
    chapterNumber: Double,
    chapterName: String,
    chapterUrl: String,
    read: Boolean,
    bookmark: Boolean,
    lastTextProgress: Long,
    readAt: Instant?,
    readDuration: Long,
): NovelHistoryWithRelations = NovelHistoryWithRelations(
    id = id,
    chapterId = chapterId,
    novelId = novelId,
    title = title,
    chapterNumber = chapterNumber,
    readAt = readAt,
    readDuration = readDuration,
    chapterName = chapterName,
    chapterUrl = chapterUrl,
    read = read,
    bookmark = bookmark,
    lastTextProgress = lastTextProgress,
    source = source,
    storedTitle = title,
    coverData = NovelCover(
        url = thumbnailUrl,
        sourceId = source,
        isNovelFavorite = favorite,
        lastModified = coverLastModified,
        novelId = novelId,
    ),
)

fun mapNovelChapter(
    id: Long,
    novelId: Long,
    url: String,
    name: String,
    read: Boolean,
    bookmark: Boolean,
    lastTextProgress: Long,
    chapterNumber: Double,
    sourceOrder: Long,
    dateFetch: Instant,
    dateUpload: Instant?,
    page: String,
    scanlator: String?,
    rawChapterNumber: Double?,
    scanlators: List<String>,
    // Never defaulted: a query leaving them out would read a chapter without its details and say nothing
    contentAccess: Int,
    unlockAt: Instant?,
    note: String?,
    thumbnail: ChapterThumbnail?,
    stats: ChapterStats,
    hasMusic: Boolean,
    exactNumber: String? = null,
    volume: String? = null,
    language: String? = null,
    coverage: String? = null,
    readDecision: String? = null,
    correction: Double? = null,
): NovelChapter = NovelChapter(
    id = id,
    novelId = novelId,
    url = url,
    name = name,
    read = read,
    bookmark = bookmark,
    lastTextProgress = lastTextProgress,
    chapterNumber = chapterNumber,
    sourceOrder = sourceOrder,
    dateFetch = dateFetch,
    dateUpload = dateUpload,
    page = page,
    scanlator = scanlator,
    scanlators = scanlators.ifEmpty { chapterGroups(emptyList(), scanlator) },
    rawChapterNumber = rawChapterNumber,
    match = mapChapterMatch(exactNumber, volume, language, coverage, readDecision, correction),
    details = mapChapterDetails(contentAccess, unlockAt, note, thumbnail, stats, hasMusic),
)
