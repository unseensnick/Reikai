package reikai.domain.chapter

import kotlinx.coroutines.flow.StateFlow
import reikai.domain.library.StoredType
import kotlin.math.abs

/**
 * A hand-made answer to whether a chapter is a copy of others, for when a rule folds or misses one: [chapterCopySets]
 * within a source, and the stitch of a merged series across them.
 */
sealed interface CopyMark {
    /** No copy of its own source's other chapters, but matched with other sources' as if unmarked. No longer
     *  written: it is what a mark made before the two rules shared their marks meant, and still means. */
    data object NeverSkip : CopyMark

    /** A copy of nothing, in its own source or another. */
    data object KeepSeparate : CopyMark

    /** A copy of every chapter carrying the same [key], whatever their numbers and sources. [isApart] is one the
     *  user had kept separate, which no rule may match, so joining it brings back no match it was split from. */
    data class Group(val key: Long, val isApart: Boolean = false) : CopyMark
}

/** Whether no rule may match the chapter with one of its own source. */
val CopyMark?.isApartInSource: Boolean get() = this == CopyMark.NeverSkip || isApart

/** Whether no rule may match the chapter with any other; only the user's own group can. */
val CopyMark?.isApart: Boolean get() = this == CopyMark.KeepSeparate || (this is CopyMark.Group && isApart)

/** Whether the user has said what the chapter matches, so a merged list shows it even where no rule can name it. */
val CopyMark?.isMatchedByHand: Boolean get() = this == CopyMark.KeepSeparate || this is CopyMark.Group

private const val NEVER_SKIP = 0L
private const val KEEP_SEPARATE = -1L

/** The mark as one number, for storage and a backup field: a fixed value each for the two that name no group,
 *  else the group's key, negative for a member kept apart; one is an epoch millisecond, so never either of them. */
fun CopyMark.toStoredValue(): Long = when (this) {
    CopyMark.NeverSkip -> NEVER_SKIP
    CopyMark.KeepSeparate -> KEEP_SEPARATE
    is CopyMark.Group -> if (isApart) -key else key
}

fun copyMarkOf(storedValue: Long): CopyMark = when (storedValue) {
    NEVER_SKIP -> CopyMark.NeverSkip
    KEEP_SEPARATE -> CopyMark.KeepSeparate
    else -> CopyMark.Group(abs(storedValue), isApart = storedValue < 0)
}

/** The marks a backup's chapters carry, by url. */
fun <T> backedUpCopyMarks(chapters: List<T>, urlOf: (T) -> String, valueOf: (T) -> Long?): Map<String, CopyMark> =
    chapters.mapNotNull { chapter ->
        valueOf(chapter)?.let { urlOf(chapter) to copyMarkOf(it) }
    }.toMap()

/** A chapter's mark, keyed by its owner and url as [ChapterNumberOverride] is, so a refresh keeps it. */
data class ChapterCopyMark(val ownerId: Long, val url: String, val mark: CopyMark)

/**
 * One marked chapter as a report on the rule needs it. [source] is the source's id for manga and its key for
 * novels; the chapter fields are null once the source drops the chapter.
 */
data class CopyMarkReport(
    val title: String,
    val source: String,
    val url: String,
    val chapterName: String?,
    val chapterNumber: Double?,
    val scanlator: String?,
    val mark: CopyMark,
)

interface ChapterCopyMarkRepository {
    /** Every mark of [type] by owner, then url. The marks are made by hand, so the whole set is held. */
    fun marks(type: StoredType): StateFlow<Map<Long, Map<String, CopyMark>>>

    /** [marks] once the table has been read, for a backup or a finish that must not take the empty seed. */
    suspend fun loadedMarks(type: StoredType): Map<Long, Map<String, CopyMark>>

    /** One owner's marks by url, read as the table stands, for a sync that runs once per series. */
    suspend fun loadedMarks(type: StoredType, ownerId: Long): Map<String, CopyMark>

    suspend fun set(type: StoredType, marks: List<ChapterCopyMark>)

    /** Stores [marks] as a backup carried them, keeping the device's own mark on a chapter that has one. */
    suspend fun restore(type: StoredType, marks: List<ChapterCopyMark>)

    suspend fun clear(type: StoredType, ownerId: Long, urls: List<String>)

    suspend fun coverage(type: StoredType, ownerId: Long, chapterId: Long, url: String): CoverageEdit?

    /** Null when the release or the revision changed before this edit landed. */
    suspend fun setCoverage(expected: CoverageEdit, coverage: ChapterCoverage?): CoverageEdit?

    suspend fun report(type: StoredType): List<CopyMarkReport>
}

/** The marks of [ownerIds] by owner, then url, read as the table stands. */
suspend fun ChapterCopyMarkRepository.loadedMarks(
    type: StoredType,
    ownerIds: Collection<Long>,
): Map<Long, Map<String, CopyMark>> = ownerIds.toSet().associateWith { loadedMarks(type, it) }

/** These marks, by owner then url, for [chapters] by id. */
fun <T> Map<Long, Map<String, CopyMark>>.byChapterId(
    chapters: List<T>,
    ownerOf: (T) -> Long,
    urlOf: (T) -> String,
    idOf: (T) -> Long,
): Map<Long, CopyMark> =
    chapters.mapNotNull { chapter -> get(ownerOf(chapter))?.get(urlOf(chapter))?.let { idOf(chapter) to it } }.toMap()
