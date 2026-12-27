package reikai.domain.merge

import reikai.domain.library.ContentType
import tachiyomi.core.common.preference.Preference

/**
 * Stitching one merge group of one content type: loading its library members' chapters and running
 * the cross-source stitch over them, and saying which ranking it would run under. The only per-type
 * part of keeping the stored stitch current, so the reconciliation itself is written once.
 */
interface MergedGroupStitcher {

    val contentType: ContentType

    /** The chapters of [contentType] the user hid, by [reikai.domain.chapter.hiddenChapterKey]. */
    val hiddenChapters: Preference<Set<String>>

    /** [groupId]'s stitch, as rows to store. Empty when the group has nothing left to stitch. */
    suspend fun stitch(groupId: Long): MergedChapterUnitRepository.GroupStitch

    /** The numbers [groupId]'s chapters are tracked by; empty for no group. */
    suspend fun trackedNumbers(groupId: Long): TrackedNumbers

    /** The ranking stamp every group of [contentType] would be stitched under now, keyed by group; a
     *  group with no library member is absent. See [rankingStamps]. */
    suspend fun rankings(): Map<Long, String>

    /** [rankings] for [groupId] alone, for a screen checking one group; null when it has no library member.
     *  A type whose stamp reads more than the member rows narrows before that read. */
    suspend fun ranking(groupId: Long): String? = rankings()[groupId]
}

/**
 * What a group's chapters are tracked by: the [trunk]'s chapters, id to number, under the ranking a stitch walks, and
 * the numbers of any member's that the user's corrections change without being on the chapter's own row.
 */
class TrackedNumbers(val trunk: Map<Long, Double> = emptyMap(), val corrected: Map<Long, Double> = emptyMap())

/**
 * Every chapter that went into a stitch, as a row to store. A chapter the stitch dropped is stored
 * with no unit rather than left out, so it counts nowhere while staleness can still see it. [chapters]
 * are the rows as loaded, since [order] must read each source's own order, not the merged restamp.
 */
fun <T> storedUnitsOf(
    chapters: List<T>,
    merged: MergedChapters<T>,
    id: (T) -> Long,
    name: (T) -> String,
    number: (T) -> Double,
    order: (T) -> Long,
): List<MergedChapterUnitRepository.StoredUnit> {
    val placed = merged.units.associateBy { it.chapterId }
    return chapters.map { chapter ->
        val unit = placed[id(chapter)]
        MergedChapterUnitRepository.StoredUnit(
            chapterId = id(chapter),
            unit = unit?.unit,
            copyOrder = unit?.copyOrder ?: 0,
            chapterName = name(chapter),
            chapterNumber = number(chapter),
            sourceOrder = order(chapter),
        )
    }
}
