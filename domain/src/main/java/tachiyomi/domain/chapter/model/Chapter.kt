package tachiyomi.domain.chapter.model

import kotlinx.serialization.json.JsonObject
import mihon.core.common.extensions.EMPTY
import reikai.domain.chapter.ChapterMatch
import reikai.domain.chapter.chapterGroups
import reikai.domain.chapter.isRecognizedChapterNumber
import reikai.domain.entry.ChapterDetails
import kotlin.time.Instant

data class Chapter(
    val id: Long,
    val mangaId: Long,
    val read: Boolean,
    val bookmark: Boolean,
    val lastPageRead: Int,
    val dateFetch: Instant,
    val sourceOrder: Long,
    val url: String,
    val name: String,
    val dateUpload: Instant?,
    val chapterNumber: Double,
    val scanlator: String?,
    val memo: JsonObject,
    // RK: pages in the chapter, 0 where the reader has never loaded it. Unknown, not empty.
    val pageCount: Int,
    val scanlators: List<String> = chapterGroups(emptyList(), scanlator), // RK: retain the download label separately
    val match: ChapterMatch = ChapterMatch.Empty, // RK: exact evidence is separate from the sort number
    val details: ChapterDetails = ChapterDetails.NONE, // RK
    // RK: the number the source itself gave, -1 for none and null until a refresh tells it. [chapterNumber] can be one
    // guessed from the chapters around it.
    val suppliedNumber: Double? = null,
) {
    val isRecognizedNumber: Boolean
        get() = isRecognizedChapterNumber(chapterNumber) // RK: the one rule novels read too

    fun copyFrom(other: Chapter): Chapter {
        return copy(
            name = other.name,
            url = other.url,
            dateUpload = other.dateUpload,
            chapterNumber = other.chapterNumber,
            scanlator = other.scanlator?.ifBlank { null }, // RK: legacy display label
            scanlators = chapterGroups(other.scanlators, other.scanlator), // RK
        )
    }

    companion object {
        fun create() = Chapter(
            id = -1,
            mangaId = -1,
            read = false,
            bookmark = false,
            lastPageRead = 0,
            dateFetch = Instant.fromEpochMilliseconds(0),
            sourceOrder = 0,
            url = "",
            name = "",
            dateUpload = null,
            chapterNumber = -1.0,
            scanlator = null,
            memo = JsonObject.EMPTY,
            pageCount = 0, // RK: unknown until the reader loads it
        )
    }
}
