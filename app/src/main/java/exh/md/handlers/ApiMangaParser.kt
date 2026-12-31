package exh.md.handlers

import eu.kanade.tachiyomi.source.model.SManga
import exh.md.dto.MangaAttributesDto
import exh.md.dto.MangaDto
import exh.md.utils.MdConstants
import exh.md.utils.asMdMap
import exh.metadata.metadata.MangaDexSearchMetadata
import exh.metadata.metadata.base.RaisedTag
import exh.util.capitalize
import exh.util.nullIfEmpty
import logcat.LogPriority
import tachiyomi.core.common.util.system.logcat
import java.util.Locale
import kotlin.math.floor

// Metadata parse only. The metadata round-trip (fetch-or-load, store, createMangaInfo) is owned by the
// MetadataSource interface, so this does not inject the FlatMetadata interactors the way Komikku's does.
class ApiMangaParser(private val lang: String) {

    /** Reads [site] over [base], the extension's details, which decide everything both can tell. */
    fun parseIntoMetadata(metadata: MangaDexSearchMetadata, site: MangaDto, base: SManga) {
        with(metadata) {
            try {
                val attributes = site.data.attributes
                mdUuid = site.data.id
                title = base.title
                altTitles = base.altTitles.nullIfEmpty()
                cover = base.thumbnail_url
                description = base.description
                status = base.status
                rating = base.rating?.let { it.score / 10f }

                fun names(type: String) = site.data.relationships.filter { it.type.equals(type, true) }
                    .mapNotNull { it.attributes?.name }.distinct()
                authors = names(MdConstants.Types.author)
                artists = names(MdConstants.Types.artist)

                langFlag = attributes.originalLanguage
                lastChapterNumber = attributes.lastChapter?.toFloatOrNull()?.let { floor(it).toInt() }

                attributes.links?.asMdMap<String>()?.let { links ->
                    links["al"]?.let { anilistId = it }
                    links["kt"]?.let { kitsuId = it }
                    links["mal"]?.let { myAnimeListId = it }
                    links["mu"]?.let { mangaUpdatesId = it }
                    links["ap"]?.let { animePlanetId = it }
                }

                fun tag(group: String, name: String) = RaisedTag(group, name, MangaDexSearchMetadata.TAG_TYPE_DEFAULT)
                tags.clear()
                // The first two go with the genre tags but aren't actually genre
                attributes.publicationDemographic?.let { tags += tag("Demographic", it.capitalize(Locale.US)) }
                attributes.contentRating?.takeUnless { it == "safe" }
                    ?.let { tags += tag("Content Rating", it.capitalize(Locale.US)) }
                attributes.tags.mapNotNullTo(tags) { site ->
                    (site.attributes.name[lang] ?: site.attributes.name["en"])?.let { tag("Tags", it) }
                }
            } catch (e: Exception) {
                logcat(LogPriority.ERROR, e) { "Error parsing MangaDex manga metadata" }
                throw e
            }
        }
    }
}

/** Gives [base] the details an extension from before API 1.7 leaves out, which auto tracking reads among others. */
internal fun MangaAttributesDto.fillGaps(base: SManga) {
    base.contentRating = base.contentRating ?: when (contentRating) {
        "safe" -> SManga.ContentRating.Everyone
        "suggestive" -> SManga.ContentRating.Teen
        "erotica" -> SManga.ContentRating.Mature
        "pornographic" -> SManga.ContentRating.Adults
        else -> null
    }
    if (base.trackers.isEmpty()) {
        val links = links?.asMdMap<String>().orEmpty()
        base.trackers = listOfNotNull(
            links["al"]?.let { SManga.Tracker.AniList to it },
            links["mal"]?.let { SManga.Tracker.MyAnimeList to it },
            // A slug for some series, while Kitsu's own id is the number
            links["kt"]?.takeIf { it.toIntOrNull() != null }?.let { SManga.Tracker.Kitsu to it },
            // Base 36 in the link, decimal in MangaUpdates' API
            links["mu"]?.toLongOrNull(36)?.let { SManga.Tracker.MangaUpdates to it.toString() },
        ).toMap()
    }
}
