package eu.kanade.domain.manga.model

import eu.kanade.tachiyomi.data.cache.CoverCache
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.ui.reader.setting.ReaderOrientation
import eu.kanade.tachiyomi.ui.reader.setting.ReadingMode
import kotlinx.datetime.TimeZoneContext
import kotlinx.datetime.number
import kotlinx.datetime.toLocalDateTime
import reikai.domain.chapter.WrittenLabel
import reikai.domain.entry.putDetails
import tachiyomi.core.common.preference.TriState
import tachiyomi.core.metadata.comicinfo.ComicInfo
import tachiyomi.core.metadata.comicinfo.ComicInfoPublishingStatus
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.manga.model.ContentRating
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.model.PreferredReadingMode
import kotlin.math.roundToInt

// TODO: move these into the domain model
val Manga.readingMode: Long
    get() = viewerFlags and ReadingMode.MASK.toLong()

val Manga.readerOrientation: Long
    get() = viewerFlags and ReaderOrientation.MASK.toLong()

fun Manga.downloadedFilter(downloadedOnly: Boolean): TriState {
    if (downloadedOnly) return TriState.ENABLED_IS
    return when (downloadedFilterRaw) {
        Manga.CHAPTER_SHOW_DOWNLOADED -> TriState.ENABLED_IS
        Manga.CHAPTER_SHOW_NOT_DOWNLOADED -> TriState.ENABLED_NOT
        else -> TriState.DISABLED
    }
}

fun Manga.chaptersFiltered(downloadedOnly: Boolean): Boolean {
    return unreadFilter != TriState.DISABLED ||
        downloadedFilter(downloadedOnly) != TriState.DISABLED ||
        bookmarkedFilter != TriState.DISABLED
}

fun Manga.toSManga(): SManga = SManga.create().also {
    it.url = url
    it.title = title
    it.artist = artist
    it.author = author
    it.description = description
    it.genres = genre.orEmpty()
    it.status = status.toInt()
    it.thumbnail_url = thumbnailUrl
    it.initialized = initialized
    it.update_strategy = updateStrategy // RK: a source that hands this copy back would reset it
    it.memo = memo
    it.putDetails(details) // RK
}

fun Manga.hasCustomCover(coverCache: CoverCache): Boolean {
    return coverCache.hasCustomCover(id)
}

/**
 * Creates a ComicInfo instance based on the manga and chapter metadata.
 */
fun getComicInfo(
    manga: Manga,
    chapter: Chapter,
    urls: List<String>,
    categories: List<String>?,
    sourceName: String,
    pageCount: Int? = null, // RK
): ComicInfo {
    val date = chapter.dateUpload?.toLocalDateTime(TimeZoneContext.System.currentTimeZone())

    return ComicInfo(
        title = ComicInfo.Title(chapter.name),
        series = ComicInfo.Series(manga.title),
        number = chapter.chapterNumber.takeIf { it >= 0 }?.let {
            if ((it.rem(1) == 0.0)) {
                ComicInfo.Number(it.toInt().toString())
            } else {
                ComicInfo.Number(it.toString())
            }
        },
        web = ComicInfo.Web(urls.joinToString(" ")),
        summary = manga.description?.let { ComicInfo.Summary(it) },
        writer = manga.author?.let { ComicInfo.Writer(it) },
        penciller = manga.artist?.let { ComicInfo.Penciller(it) },
        translator = chapter.scanlator?.takeIf { it.isNotEmpty() }?.let { ComicInfo.Translator(it) },
        genre = manga.genre?.let { ComicInfo.Genre(it.joinToString()) },
        publishingStatus = ComicInfo.PublishingStatusTachiyomi(
            ComicInfoPublishingStatus.toComicInfoValue(manga.status),
        ),
        categories = categories?.let { ComicInfo.CategoriesTachiyomi(it.joinToString()) },
        source = ComicInfo.SourceMihon(sourceName),
        inker = null,
        colorist = null,
        letterer = null,
        coverArtist = null,
        tags = null,
        year = date?.year?.let { ComicInfo.Year(it) },
        month = date?.month?.number?.let { ComicInfo.Month(it) },
        day = date?.day?.let { ComicInfo.Day(it) },
        // RK --> what the source tells beyond the older fields (mihon 63a691cc9)
        languageISO = (chapter.match.language ?: manga.details.language)?.let { ComicInfo.LanguageISO(it) },
        notes = chapter.details.note?.let { ComicInfo.Notes(it) },
        volume = (chapter.match.volume?.toDoubleOrNull() ?: WrittenLabel(chapter.name).volume)
            ?.takeIf { it % 1 == 0.0 }?.let { ComicInfo.Volume(it.toInt().toString()) },
        pageCount = pageCount?.let { ComicInfo.PageCount(it.toString()) },
        manga = when (manga.details.preferredReadingMode) {
            PreferredReadingMode.RightToLeft -> ComicInfo.Manga("YesAndRightToLeft")
            PreferredReadingMode.LeftToRight -> ComicInfo.Manga("No")
            else -> null
        },
        ageRating = when (manga.details.contentRating) {
            ContentRating.Everyone -> "Everyone"
            ContentRating.Teen -> "Teen"
            ContentRating.Mature -> "Mature 17+"
            ContentRating.Adults -> "Adults Only 18+"
            null -> null
        }?.let(ComicInfo::AgeRating),
        // From 0.0 to 5.0 with one decimal
        communityRating = manga.details.rating
            ?.let { ComicInfo.CommunityRating(((it.score / 2.0).roundToInt() / 10.0).toString()) },
        // RK <--
    )
}
