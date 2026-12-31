package reikai.domain.entry

import androidx.compose.runtime.Immutable
import eu.kanade.tachiyomi.source.model.SManga
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import mihon.domain.manga.model.toDomain
import mihon.domain.manga.model.toSManga
import tachiyomi.domain.manga.model.ContentRating
import tachiyomi.domain.manga.model.ExternalLink
import tachiyomi.domain.manga.model.ExtraInfo
import tachiyomi.domain.manga.model.MangaRating
import tachiyomi.domain.manga.model.MangaStats
import tachiyomi.domain.manga.model.MangaTracker
import tachiyomi.domain.manga.model.PreferredReadingMode
import java.io.ObjectStreamException
import java.io.Serializable as JavaSerializable

/**
 * What a source on extension API 1.7 tells of a series beyond the older fields, on a manga and a novel alike
 * (mihon f8d0357e2). [NONE] is a source that tells nothing.
 */
@Serializable
@Immutable
data class SourceDetails(
    val altTitles: List<String> = emptyList(),
    val banner: String? = null,
    val language: String? = null,
    val originalLanguage: String? = null,
    val contentRating: ContentRating? = null,
    val rating: MangaRating? = null,
    val preferredReadingMode: PreferredReadingMode? = null,
    val externalLinks: List<ExternalLink> = emptyList(),
    val extraInfo: List<ExtraInfo> = emptyList(),
    val trackers: Map<MangaTracker, String> = emptyMap(),
    val stats: MangaStats = MangaStats(),
) : JavaSerializable {

    /** These over [stored]: one the source leaves out keeps what is stored, the rule every other detail follows. */
    fun over(stored: SourceDetails) = SourceDetails(
        altTitles = altTitles.ifEmpty { stored.altTitles },
        banner = banner ?: stored.banner,
        language = language ?: stored.language,
        originalLanguage = originalLanguage ?: stored.originalLanguage,
        contentRating = contentRating ?: stored.contentRating,
        rating = rating ?: stored.rating,
        preferredReadingMode = preferredReadingMode ?: stored.preferredReadingMode,
        externalLinks = externalLinks.ifEmpty { stored.externalLinks },
        extraInfo = extraInfo.ifEmpty { stored.extraInfo },
        trackers = trackers.ifEmpty { stored.trackers },
        stats = if (stats == NONE.stats) stored.stats else stats,
    )

    /** The series' id on [trackerId], one of the app's trackers. */
    fun idOn(trackerId: Long): String? = trackers.entries.find { it.key.trackerId == trackerId }?.value

    @Throws(ObjectStreamException::class)
    private fun writeReplace(): Any = Saved(Json.encodeToString(this))

    // The value types are not Java-serializable, so a saved screen carries them as text, as Manga's does
    private class Saved(private val data: String) : JavaSerializable {
        @Throws(ObjectStreamException::class)
        private fun readResolve(): Any = Json.decodeFromString<SourceDetails>(data)
    }

    companion object {
        val NONE = SourceDetails()
    }
}

/** What this source tells beyond the older fields. */
fun SManga.sourceDetails() = SourceDetails(
    altTitles = altTitles.filter { it.isNotBlank() }.distinct(),
    banner = banner?.ifBlank { null },
    language = language?.ifBlank { null }?.lowercase(),
    originalLanguage = originalLanguage?.ifBlank { null }?.lowercase(),
    contentRating = contentRating?.toDomain(),
    rating = rating?.toDomain(),
    preferredReadingMode = readingMode?.toDomain(),
    externalLinks = externalLinks.toDomain(),
    extraInfo = extraInfo.toDomain(),
    trackers = trackers.toDomain(),
    stats = stats.toDomain(),
)

/** Hands a stored series' [details] back to its source, which may read them on a refresh. */
fun SManga.putDetails(details: SourceDetails) {
    altTitles = details.altTitles
    banner = details.banner
    language = details.language
    originalLanguage = details.originalLanguage
    contentRating = details.contentRating?.toSManga()
    rating = details.rating?.toSManga()
    readingMode = details.preferredReadingMode?.toSManga()
    externalLinks = details.externalLinks.toSManga()
    extraInfo = details.extraInfo.toSManga()
    trackers = details.trackers.toSManga()
    stats = details.stats.toSManga()
}
