package tachiyomi.data

import app.cash.sqldelight.ColumnAdapter
import eu.kanade.tachiyomi.source.model.UpdateStrategy
import kotlinx.datetime.LocalDate
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import mihon.core.common.extensions.toByteArray
import mihon.core.common.extensions.toJsonObject
import tachiyomi.domain.chapter.model.ChapterStats
import tachiyomi.domain.chapter.model.ChapterThumbnail
import tachiyomi.domain.manga.model.ContentRating
import tachiyomi.domain.manga.model.ExternalLink
import tachiyomi.domain.manga.model.ExtraInfo
import tachiyomi.domain.manga.model.MangaRating
import tachiyomi.domain.manga.model.MangaStats
import tachiyomi.domain.manga.model.MangaTracker
import tachiyomi.domain.track.model.TrackDate
import kotlin.time.Instant

object InstantColumnAdapter : ColumnAdapter<Instant, Long> {
    override fun decode(databaseValue: Long): Instant = Instant.fromEpochMilliseconds(databaseValue)
    override fun encode(value: Instant): Long = value.toEpochMilliseconds()
}

private const val LIST_OF_STRINGS_SEPARATOR = ", "
object LocalDateColumnAdapter : ColumnAdapter<LocalDate, Long> {
    override fun decode(databaseValue: Long): LocalDate = LocalDate.fromEpochDays(databaseValue)
    override fun encode(value: LocalDate): Long = value.toEpochDays()
}

object TrackDateColumnAdapter : ColumnAdapter<TrackDate, String> {
    override fun decode(databaseValue: String): TrackDate = TrackDate.parse(databaseValue)
    override fun encode(value: TrackDate): String = value.toString()
}

object StringListColumnAdapter : ColumnAdapter<List<String>, String> {
    override fun decode(databaseValue: String) = if (databaseValue.isEmpty()) {
        emptyList()
    } else {
        databaseValue.split(LIST_OF_STRINGS_SEPARATOR)
    }
    override fun encode(value: List<String>) = value.joinToString(
        separator = LIST_OF_STRINGS_SEPARATOR,
    )
}

// RK --> Keep the comma-separated genre adapter for columns whose stored format has not changed.
object JsonStringListColumnAdapter : ColumnAdapter<List<String>, String> {
    override fun decode(databaseValue: String): List<String> =
        if (databaseValue == "[]") emptyList() else Json.decodeFromString(databaseValue)
    override fun encode(value: List<String>): String = Json.encodeToString(value)
}
// RK <--

object UpdateStrategyColumnAdapter : ColumnAdapter<UpdateStrategy, Long> {
    override fun decode(databaseValue: Long): UpdateStrategy =
        UpdateStrategy.entries.getOrElse(databaseValue.toInt()) { UpdateStrategy.ALWAYS_UPDATE }

    override fun encode(value: UpdateStrategy): Long = value.ordinal.toLong()
}

object MemoColumnAdapter : ColumnAdapter<JsonObject, ByteArray> {
    override fun decode(databaseValue: ByteArray): JsonObject = databaseValue.toJsonObject()
    override fun encode(value: JsonObject): ByteArray = value.toByteArray()
}

// SQLite has one integer type, so a column holding a value that cannot exceed Int range narrows
// here rather than at every call site that reads or writes it.
object IntColumnAdapter : ColumnAdapter<Int, Long> {
    override fun decode(databaseValue: Long): Int = databaseValue.toInt()
    override fun encode(value: Int): Long = value.toLong()
}

// Mihon's adapters for API 1.7 (mihon f8d0357e2). Most rows hold no details, so an empty value is never parsed.
private val json = Json { ignoreUnknownKeys = true }

object ContentRatingColumnAdapter : ColumnAdapter<ContentRating, Long> {
    override fun decode(databaseValue: Long): ContentRating =
        ContentRating.fromCode(databaseValue.toInt()) ?: ContentRating.Everyone

    override fun encode(value: ContentRating): Long = value.code.toLong()
}

object ExternalLinksColumnAdapter : ColumnAdapter<List<ExternalLink>, String> {
    override fun decode(databaseValue: String): List<ExternalLink> =
        if (databaseValue == "[]") emptyList() else json.decodeFromString(databaseValue)
    override fun encode(value: List<ExternalLink>): String = json.encodeToString(value)
}

object ExtraInfoColumnAdapter : ColumnAdapter<List<ExtraInfo>, String> {
    override fun decode(databaseValue: String): List<ExtraInfo> =
        if (databaseValue == "[]") emptyList() else json.decodeFromString(databaseValue)
    override fun encode(value: List<ExtraInfo>): String = json.encodeToString(value)
}

object MangaTrackersColumnAdapter : ColumnAdapter<Map<MangaTracker, String>, String> {
    override fun decode(databaseValue: String): Map<MangaTracker, String> =
        if (databaseValue == "{}") {
            emptyMap()
        } else {
            json.decodeFromString<Map<String, String>>(databaseValue)
                .mapNotNull { (key, id) -> MangaTracker.fromKey(key)?.let { it to id } }
                .toMap()
        }

    override fun encode(value: Map<MangaTracker, String>): String = json.encodeToString(value.mapKeys { it.key.key })
}

object MangaStatsColumnAdapter : ColumnAdapter<MangaStats, String> {
    private val none = MangaStats()

    override fun decode(databaseValue: String): MangaStats =
        if (databaseValue == "{}") none else json.decodeFromString(databaseValue)

    override fun encode(value: MangaStats): String = json.encodeToString(value)
}

object MangaRatingColumnAdapter : ColumnAdapter<MangaRating, String> {
    override fun decode(databaseValue: String): MangaRating = json.decodeFromString(databaseValue)
    override fun encode(value: MangaRating): String = json.encodeToString(value)
}

object ChapterStatsColumnAdapter : ColumnAdapter<ChapterStats, String> {
    private val none = ChapterStats()

    override fun decode(databaseValue: String): ChapterStats =
        if (databaseValue == "{}") none else json.decodeFromString(databaseValue)

    override fun encode(value: ChapterStats): String = json.encodeToString(value)
}

object ChapterThumbnailColumnAdapter : ColumnAdapter<ChapterThumbnail, String> {
    override fun decode(databaseValue: String): ChapterThumbnail = json.decodeFromString(databaseValue)
    override fun encode(value: ChapterThumbnail): String = json.encodeToString(value)
}
