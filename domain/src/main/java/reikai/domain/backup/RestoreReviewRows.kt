package reikai.domain.backup

import reikai.domain.library.StoredType
import reikai.domain.source.SourceKey
import kotlin.time.Instant

/** What the restore's duplicate review reads, for either content type. */
interface RestoreReviewRows {
    /** Up to [limit] library favourites; a text longer than [maxTextBytes] reads as null. */
    suspend fun favorites(type: StoredType, limit: Long, maxTextBytes: Long): List<RestoreReviewRow>

    /** The highest row id of [type]'s table, 0 when it is empty. */
    suspend fun maxId(type: StoredType): Long
}

data class RestoreReviewRow(
    val id: Long,
    val source: SourceKey?,
    val title: String?,
    val author: String?,
    /** Hidden from the library or already in a merged series. */
    val blocked: Boolean,
    /** When it joined the library. */
    val favoriteAt: Instant?,
)
