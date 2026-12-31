package tachiyomi.domain.manga.model

import eu.kanade.tachiyomi.source.model.UpdateStrategy
import kotlinx.serialization.json.JsonObject
import reikai.domain.entry.SourceDetails // RK
import kotlin.time.Instant

data class MangaRemoteUpdate(
    val id: Long,
    val title: String?,
    val author: String?,
    val artist: String?,
    val description: String?,
    val genre: List<String>?,
    val status: Long,
    val thumbnailUrl: String?,
    val updateStrategy: UpdateStrategy,
    val memo: JsonObject,
    val initialized: Boolean?, // RK: null keeps the stored flag, for a fetch that brought no details
    val coverLastModified: Instant?,
    val details: SourceDetails? = null, // RK: null leaves the stored ones
)
