package reikai.domain.chapter

import dev.zacsweers.metro.Inject
import reikai.domain.library.StoredType
import reikai.domain.merge.ChapterLabel
import reikai.domain.merge.ReconcileMergedChapters

/**
 * The chapter the number dialog corrects: [number] as stored, [sourceNumber] only when that is a correction,
 * and [suggestion] the number its out-of-line hint offers ([ChapterNumberHint]), which the dialog opens on.
 */
data class ChapterNumberEdit(
    val type: StoredType,
    val ownerId: Long,
    val url: String,
    val name: String,
    val number: Double,
    val sourceNumber: Double?,
    val suggestion: Double?,
)

/** Correcting a chapter's number, and putting the source's back, the same way for both content types. */
@Inject
class EditChapterNumber(
    private val overrides: ChapterNumberOverrideRepository,
    private val reconcileMergedChapters: ReconcileMergedChapters,
) {

    suspend fun edit(type: StoredType, ownerId: Long, url: String, name: String, number: Double, suggestion: Double?) =
        ChapterNumberEdit(
            type,
            ownerId,
            url,
            name,
            number,
            overrides.getByOwner(type, ownerId)[url]?.sourceNumber,
            suggestion,
        )

    /**
     * Stores [number] on the chapter, or puts the source's own back for null or a number equal to it, unless
     * [isReadOtherwise]. A corrected chapter leaves a merged series' stitch stale, so the pass reconciles it.
     */
    suspend fun save(edit: ChapterNumberEdit, number: Double?) {
        reconcileMergedChapters.afterPass {
            val isSources = number == (edit.sourceNumber ?: edit.number)
            if (number == null || (isSources && !isReadOtherwise(edit, number))) {
                overrides.clear(edit.type, edit.ownerId, edit.url)
            } else {
                overrides.set(edit.type, edit.ownerId, edit.url, number)
            }
        }
    }

    /**
     * Whether a merged novel pairs the chapter on another number than the source's [number]: the one its name shows,
     * or one a correction before it carried on to it. Only a stored correction says the source's is right.
     */
    private suspend fun isReadOtherwise(edit: ChapterNumberEdit, number: Double): Boolean {
        if (edit.type != StoredType.NOVELS) return false
        val named = ChapterLabel.chapterNumber(edit.name)
        return (named != null && named != number) ||
            overrides.getByOwner(edit.type, edit.ownerId).keys.any { it != edit.url }
    }
}
