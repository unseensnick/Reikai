package tachiyomi.domain.chapter.model

import kotlinx.serialization.json.JsonObject
import reikai.domain.entry.ChapterDetails
import kotlin.time.Instant

data class ChapterRemoteUpdate(
    val id: Long,
    val name: String,
    val scanlator: String?,
    val chapterNumber: Double,
    val dateUpload: Instant?,
    val sourceOrder: Long,
    val memo: JsonObject,
    val scanlators: List<String> = listOfNotNull(scanlator), // RK: the legacy credit stays readable
    // RK --> null leaves the stored ones
    val details: ChapterDetails? = null,
    val language: String? = null,
    // RK <--
)
