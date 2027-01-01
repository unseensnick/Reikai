package reikai.domain.merge

import reikai.domain.chapter.ChapterIdentity
import reikai.domain.chapter.ChapterMatch
import reikai.domain.chapter.CopyMark
import reikai.domain.chapter.chapterCoverage
import reikai.domain.chapter.chapterNumberKey
import reikai.domain.chapter.contributingParts
import reikai.domain.chapter.trackingNumbers
import reikai.domain.chapter.trackingValue
import reikai.domain.library.ContentType
import reikai.domain.novel.NovelChapterAggregation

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
    val gaps: Map<Long, Double> = emptyMap(),
)

/** Read flags stay on their releases. Only the same confirmed part on the same mapped unit
 * can supply completion to the tracked edition. A manual join alone does not establish coverage. */
internal fun <T> trackedEdition(
    chapters: List<T>,
    members: Collection<List<T>>,
    stitch: List<ChapterUnit>,
    id: (T) -> Long,
    order: (T) -> Long,
    mark: (T) -> CopyMark?,
    name: (T) -> String,
    number: (T) -> Double,
    match: (T) -> ChapterMatch,
    read: (T) -> Boolean,
): TrackedNumbers {
    val units = stitch.associate { it.chapterId to it.unit }
    val complete = mutableSetOf<Long>()
    if (chapters.any { match(it).coverage != null }) {
        val targets = chapters.filter { match(it).coverage != null }.groupBy { units[id(it)] }
        members.forEach { source ->
            for (chapter in source.contributingParts(name, number, match, read)) {
                val unit = units[id(chapter)] ?: continue
                val target = targets[unit]?.singleOrNull() ?: continue
                if (match(target).coverage != match(chapter).coverage) continue
                val from = ChapterIdentity(name(chapter), number(chapter), match(chapter))
                val to = ChapterIdentity(name(target), number(target), match(target))
                if (from.language != to.language) continue
                // One source naming the volume the other leaves out is no difference
                if (from.volume != null && to.volume != null && from.volume != to.volume) continue
                complete.add(id(target))
                complete.add(id(chapter))
            }
        }
    }
    val numbers = chapters.trackingNumbers(name, number, match) { read(it) || id(it) in complete }
    val trunk = chapters.indices.associate { id(chapters[it]) to numbers[it] }
    val gaps = alignedGaps(chapters, members, units, id, order, mark, name, number, match)
    return TrackedNumbers(trunk, complete, gaps)
}

// A stitched number can be a coincidence, especially on a source that counts list positions.
// Require two agreeing positions and an unbroken run, even beyond the leading source's newest release.
private fun <T> alignedGaps(
    trunk: List<T>,
    members: Collection<List<T>>,
    units: Map<Long, Int>,
    id: (T) -> Long,
    order: (T) -> Long,
    mark: (T) -> CopyMark?,
    name: (T) -> String,
    rawNumber: (T) -> Double,
    match: (T) -> ChapterMatch,
): Map<Long, Double> {
    if (trunk.size < 2 || members.size < 2) return emptyMap()
    fun number(row: T): Double {
        val value = rawNumber(row)
        return if (value % 1 == 0.0) value else ChapterIdentity(name(row), value, match(row)).trackingValue()
    }
    fun unit(row: T) = units[id(row)]
    val occupied = trunk.mapNotNullTo(hashSetOf(), ::unit)
    if (units.values.all { it in occupied }) return emptyMap()

    fun claims(rows: List<T>) = buildMap<Float, Int> {
        for (row in rows) {
            val key = chapterNumberKey(number(row))
            put(key, (get(key) ?: 0) + 1)
            // Even an uncompleted part or range rules out borrowing its number.
            val coverage = chapterCoverage(match(row).coverage) ?: continue
            for (n in coverage.first..coverage.last) put(n.toFloat(), 2)
        }
    }

    fun ordinary(row: T, edition: ChapterIdentity): Boolean {
        val label = ChapterIdentity(name(row), number(row), match(row))
        if (label.extra || (label.partial && !label.standaloneTitle) || label.volume != edition.volume ||
            label.language != edition.language
        ) {
            return false
        }
        if (label.number <= 0 || label.number.toInt().toDouble() != label.number) return false
        if (label.exact?.toDoubleOrNull() != label.number) return false
        val written = name(row).trim().toDoubleOrNull() ?: ChapterLabel.chapterNumber(name(row))
        return written == label.number || (written == null && label.match.exactNumber != null)
    }

    fun evidence(row: T, other: T): String? {
        val group = mark(row) as? CopyMark.Group
        if (group != null && (mark(other) as? CopyMark.Group)?.key == group.key) return "group:${group.key}"
        val title = NovelChapterAggregation.normalizedTitle(name(row))
        val otherTitle = NovelChapterAggregation.normalizedTitle(name(other))
        if (title.isEmpty() || otherTitle.isEmpty()) return "number:${number(row)}"
        if (title != otherTitle) return null
        // Repeated captions like "Title 2" and "Title 4" can describe a generic placeholder.
        return title.filter(Char::isLetter).ifEmpty { null }
    }

    val primary = trunk.sortedBy(order)
    val positions = primary.indices.groupBy { unit(primary[it]) }
    val claimed = claims(primary)
    val latest = primary.maxOf(::number)
    val result = mutableMapOf<Long, Double>()
    for (member in members) {
        if (member.size < 3 || member.none { unit(it) !in occupied }) continue
        val rows = member.sortedBy(order)
        // A shared unit numbered differently anywhere in this edition rules out extrapolation.
        if (rows.any { row ->
                val shared = positions[unit(row) ?: return@any false] ?: return@any false
                shared.any { number(row) != number(primary[it]) }
            }
        ) {
            continue
        }
        val counts = claims(rows)
        var from = -1
        for (end in rows.indices) {
            val current = unit(rows[end])
            if (current != null && current !in occupied) continue
            val start = from
            from = end
            if (start < 0 || current == null) continue
            if (start + 1 == end && number(rows[start]) != latest && number(rows[end]) != latest) continue
            val first = positions[unit(rows[start]) ?: continue]?.singleOrNull() ?: continue
            val last = positions[current]?.singleOrNull() ?: continue
            if (kotlin.math.abs(last - first) != 1 || order(primary[first]) == order(primary[last])) continue
            val left = rows[start]
            val right = rows[end]
            val step = (number(right) - number(left)) / (end - start)
            if (step != 1.0 && step != -1.0) continue
            val edition = ChapterIdentity(name(left), number(left), match(left))
            if ((start..end).any { i ->
                    val row = rows[i]
                    val key = chapterNumberKey(number(row))
                    number(row) != number(left) + step * (i - start) || counts[key] != 1 ||
                        (i > start && order(rows[i - 1]) == order(row)) || !ordinary(row, edition) ||
                        (i != start && i != end && (key in claimed || mark(row) != null))
                }
            ) {
                continue
            }
            fun anchor(row: T, other: T): String? {
                if (number(row) != number(other) || claimed[chapterNumberKey(number(row))] != 1) return null
                return if (ordinary(other, edition)) evidence(row, other) else null
            }
            val before = anchor(left, primary[first]) ?: continue
            val after = anchor(right, primary[last]) ?: continue
            if (before == after) continue
            for (i in start + 1 until end) result[id(rows[i])] = number(rows[i])

            val direction = step.toInt()
            var previous = if (direction > 0) end else start
            if (number(rows[previous]) != latest) continue
            while (previous + direction in rows.indices) {
                val index = previous + direction
                val row = rows[index]
                val key = chapterNumberKey(number(row))
                if (number(row) != number(rows[previous]) + 1 || order(row) == order(rows[previous]) ||
                    unit(row) == null || key in claimed || counts[key] != 1 || mark(row) != null ||
                    !ordinary(row, edition)
                ) {
                    break
                }
                result[id(row)] = number(row)
                previous = index
            }
        }
    }
    return result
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
