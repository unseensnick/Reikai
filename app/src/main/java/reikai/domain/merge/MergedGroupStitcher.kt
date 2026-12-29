package reikai.domain.merge

import reikai.domain.chapter.ChapterIdentity
import reikai.domain.chapter.ChapterMatch
import reikai.domain.chapter.contributingParts
import reikai.domain.chapter.trackingNumbers
import reikai.domain.library.ContentType

/**
 * Stitching one merge group of one content type: loading its library members' chapters and running
 * the cross-source stitch over them, and saying which ranking it would run under. The only per-type
 * part of keeping the stored stitch current, so the reconciliation itself is written once.
 */
interface MergedGroupStitcher {

    val contentType: ContentType

    /** [groupId]'s stitch, as rows to store. Empty when the group has nothing left to stitch. */
    suspend fun stitch(groupId: Long): MergedChapterUnitRepository.GroupStitch

    /** The numbers [groupId]'s chapters are tracked by; empty for no group. */
    suspend fun trackedNumbers(groupId: Long, stitch: List<ChapterUnit>, wasRead: Set<Long>): TrackedNumbers

    /** The ranking stamp every group of [contentType] would be stitched under now, keyed by group; a
     *  group with no library member is absent. See [rankingStamps]. */
    suspend fun rankings(): Map<Long, String>

    /** [rankings] for [groupId] alone, for a screen checking one group; null when it has no library member.
     *  A type whose stamp reads more than the member rows narrows before that read. */
    suspend fun ranking(groupId: Long): String? = rankings()[groupId]
}

/** The tracked edition's chapter ids and the numbers it can report, under the ranking a stitch walks. */
class TrackedNumbers(
    val trunk: Map<Long, Double> = emptyMap(),
    val completed: Set<Long> = emptySet(),
)

/** Read flags stay on their releases. Only the same confirmed part on the same mapped unit
 * can supply completion to the tracked edition. A manual join alone does not establish coverage. */
internal fun <T> trackedEdition(
    chapters: List<T>,
    members: Collection<List<T>>,
    stitch: List<ChapterUnit>,
    id: (T) -> Long,
    name: (T) -> String,
    number: (T) -> Double,
    match: (T) -> ChapterMatch,
    read: (T) -> Boolean,
): TrackedNumbers {
    val complete = mutableSetOf<Long>()
    if (chapters.any { match(it).coverage != null }) {
        val units = stitch.associate { it.chapterId to it.unit }
        val targets = chapters.filter { match(it).coverage != null }.groupBy { units[id(it)] }
        members.forEach { source ->
            for (chapter in source.contributingParts(name, number, match, read)) {
                val unit = units[id(chapter)] ?: continue
                val target = targets[unit]?.singleOrNull() ?: continue
                if (match(target).coverage != match(chapter).coverage) continue
                val from = ChapterIdentity(name(chapter), number(chapter), match(chapter))
                val to = ChapterIdentity(name(target), number(target), match(target))
                if (from.language != to.language || from.volume != to.volume) continue
                complete.add(id(target))
                complete.add(id(chapter))
            }
        }
    }
    val numbers = chapters.trackingNumbers(name, number, match) { read(it) || id(it) in complete }
    return TrackedNumbers(chapters.indices.associate { id(chapters[it]) to numbers[it] }, complete)
}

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
