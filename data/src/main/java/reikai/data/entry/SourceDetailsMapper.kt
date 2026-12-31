package reikai.data.entry

import reikai.domain.entry.SourceDetails
import tachiyomi.data.MangaQueries
import tachiyomi.data.NovelsQueries
import tachiyomi.domain.manga.model.ContentRating
import tachiyomi.domain.manga.model.ExternalLink
import tachiyomi.domain.manga.model.ExtraInfo
import tachiyomi.domain.manga.model.MangaRating
import tachiyomi.domain.manga.model.MangaStats
import tachiyomi.domain.manga.model.MangaTracker
import tachiyomi.domain.manga.model.PreferredReadingMode

/** The details columns of a manga or a novel row, in the order both tables hold them. */
internal fun mapSourceDetails(
    altTitles: List<String>,
    banner: String?,
    language: String?,
    originalLanguage: String?,
    contentRating: ContentRating?,
    rating: MangaRating?,
    readingMode: Long?,
    externalLinks: List<ExternalLink>,
    extraInfo: List<ExtraInfo>,
    trackers: Map<MangaTracker, String>,
    stats: MangaStats,
): SourceDetails = SourceDetails(
    altTitles = altTitles,
    banner = banner,
    language = language,
    originalLanguage = originalLanguage,
    contentRating = contentRating,
    rating = rating,
    preferredReadingMode = readingMode?.toInt()?.let(PreferredReadingMode::fromCode),
    externalLinks = externalLinks,
    extraInfo = extraInfo,
    trackers = trackers,
    stats = stats,
)

@IgnorableReturnValue
internal suspend fun MangaQueries.setDetails(id: Long, details: SourceDetails): Long = setDetails(
    remoteAltTitles = details.altTitles,
    remoteBanner = details.banner,
    remoteLanguage = details.language,
    remoteOriginalLanguage = details.originalLanguage,
    remoteContentRating = details.contentRating,
    remoteRating = details.rating,
    remoteReadingMode = details.preferredReadingMode?.code?.toLong(),
    remoteExternalLinks = details.externalLinks,
    remoteExtraInfo = details.extraInfo,
    remoteTrackers = details.trackers,
    remoteStats = details.stats,
    id = id,
)

@IgnorableReturnValue
internal suspend fun NovelsQueries.setDetails(id: Long, details: SourceDetails): Long = setDetails(
    remoteAltTitles = details.altTitles,
    remoteBanner = details.banner,
    remoteLanguage = details.language,
    remoteOriginalLanguage = details.originalLanguage,
    remoteContentRating = details.contentRating,
    remoteRating = details.rating,
    remoteReadingMode = details.preferredReadingMode?.code?.toLong(),
    remoteExternalLinks = details.externalLinks,
    remoteExtraInfo = details.extraInfo,
    remoteTrackers = details.trackers,
    remoteStats = details.stats,
    id = id,
)
