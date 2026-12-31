package eu.kanade.tachiyomi.data.backup.models

import kotlinx.serialization.Serializable
import kotlinx.serialization.protobuf.ProtoNumber
import reikai.domain.entry.ChapterDetails
import reikai.domain.entry.SourceDetails
import tachiyomi.domain.chapter.model.ChapterStats
import tachiyomi.domain.chapter.model.ChapterThumbnail
import tachiyomi.domain.chapter.model.ContentAccess
import tachiyomi.domain.manga.model.ContentRating
import tachiyomi.domain.manga.model.ExternalLink
import tachiyomi.domain.manga.model.ExtraInfo
import tachiyomi.domain.manga.model.MangaRating
import tachiyomi.domain.manga.model.MangaStats
import tachiyomi.domain.manga.model.MangaTracker
import tachiyomi.domain.manga.model.PreferredReadingMode
import kotlin.time.Instant

@Serializable
class BackupExternalLink(
    @ProtoNumber(1) var label: String,
    @ProtoNumber(2) var url: String,
    @ProtoNumber(3) var language: String? = null,
)

@Serializable
class BackupExtraInfo(
    @ProtoNumber(1) var label: String,
    @ProtoNumber(2) var value: String,
)

/**
 * A series' [SourceDetails], which [BackupManga] and [BackupNovel] both carry on Mihon's numbers (114 to 127).
 * Inherited fields are written beside the entry's own, so the file reads as Mihon's does.
 */
@Serializable
abstract class BackupSourceDetailsFields {
    @ProtoNumber(114)
    var altTitles: List<String> = emptyList()

    @ProtoNumber(115)
    var banner: String? = null

    @ProtoNumber(116)
    var sourceLanguage: String? = null

    @ProtoNumber(117)
    var contentRating: Int? = null

    @ProtoNumber(118)
    var score: Int? = null

    @ProtoNumber(119)
    var readingMode: Int? = null

    @ProtoNumber(120)
    var votes: Int? = null

    @ProtoNumber(121)
    var originalLanguage: String? = null

    @ProtoNumber(122)
    var externalLinks: List<BackupExternalLink> = emptyList()

    @ProtoNumber(123)
    var trackers: Map<String, String> = emptyMap()

    @ProtoNumber(124)
    var views: Long? = null

    @ProtoNumber(125)
    var likes: Long? = null

    @ProtoNumber(126)
    var followers: Long? = null

    @ProtoNumber(127)
    var extraInfo: List<BackupExtraInfo> = emptyList()
}

fun BackupSourceDetailsFields.sourceDetails() = SourceDetails(
    altTitles = altTitles,
    banner = banner,
    language = sourceLanguage?.lowercase(),
    originalLanguage = originalLanguage?.lowercase(),
    contentRating = contentRating?.let(ContentRating::fromCode),
    rating = score?.let { MangaRating(it.coerceIn(0, 100), votes?.takeIf { votes -> votes >= 0 }) },
    preferredReadingMode = readingMode?.let(PreferredReadingMode::fromCode),
    externalLinks = externalLinks.map { ExternalLink(it.label, it.url, it.language?.lowercase()) },
    extraInfo = extraInfo.map { ExtraInfo(it.label, it.value) },
    trackers = trackers.mapNotNull { (key, id) -> MangaTracker.fromKey(key)?.let { it to id } }.toMap(),
    stats = MangaStats(
        views = views?.takeIf { it >= 0 },
        likes = likes?.takeIf { it >= 0 },
        followers = followers?.takeIf { it >= 0 },
    ),
)

fun BackupSourceDetailsFields.putDetails(details: SourceDetails) {
    altTitles = details.altTitles
    banner = details.banner
    sourceLanguage = details.language
    contentRating = details.contentRating?.code
    score = details.rating?.score
    votes = details.rating?.votes
    readingMode = details.preferredReadingMode?.code
    originalLanguage = details.originalLanguage
    externalLinks = details.externalLinks.map { BackupExternalLink(it.label, it.url, it.language) }
    trackers = details.trackers.mapKeys { it.key.key }
    views = details.stats.views
    likes = details.stats.likes
    followers = details.stats.followers
    extraInfo = details.extraInfo.map { BackupExtraInfo(it.label, it.value) }
}

/**
 * A chapter's [ChapterDetails] on Mihon's numbers (19 to 25). The access is declared by each chapter, since its 18
 * was already taken in a novel's.
 */
@Serializable
abstract class BackupChapterDetailsFields {
    abstract var contentAccess: Int

    @ProtoNumber(19)
    var note: String? = null

    @ProtoNumber(20)
    var unlockAt: Long? = null

    @ProtoNumber(21)
    var thumbnailUrl: String? = null

    @ProtoNumber(22)
    var thumbnailAspectRatio: Double = 1.0

    @ProtoNumber(23)
    var views: Long? = null

    @ProtoNumber(24)
    var likes: Long? = null

    @ProtoNumber(25)
    var hasMusic: Boolean = false
}

fun BackupChapterDetailsFields.chapterDetails() = ChapterDetails(
    contentAccess = ContentAccess.of(contentAccess, unlockAt?.let(Instant::fromEpochMilliseconds)),
    note = note,
    thumbnail = ChapterThumbnail.of(thumbnailUrl, thumbnailAspectRatio),
    stats = ChapterStats(views?.takeIf { it >= 0 }, likes?.takeIf { it >= 0 }),
    hasMusic = hasMusic,
)

fun BackupChapterDetailsFields.putDetails(details: ChapterDetails) {
    contentAccess = details.contentAccess.code
    unlockAt = (details.contentAccess as? ContentAccess.Scheduled)?.unlockAt?.toEpochMilliseconds()
    note = details.note
    thumbnailUrl = details.thumbnail?.url
    thumbnailAspectRatio = details.thumbnail?.aspectRatio ?: 1.0
    views = details.stats.views
    likes = details.stats.likes
    hasMusic = details.hasMusic
}
