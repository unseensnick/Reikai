package reikai.domain.manga

import reikai.domain.chapter.chapterNumberKey
import reikai.domain.chapter.isRecognizedChapterNumber
import reikai.domain.merge.ChapterUnit
import kotlin.math.floor

private const val MIN_CHAPTERS = 20
private const val MIN_SHARE = 0.2

/**
 * The source of a merged series whose chapters may be paired with others' wrongly, or null. One listing much of
 * itself both whole and in parts (535, 535.1, 535.5) can give the whole number to another chapter than its parts',
 * which nothing in its list shows. Named only while the unified list mostly shows its copies, since the other
 * source's copy shown in their place is the answer the warning suggests. A few such chapters are common and mean
 * nothing.
 */
fun mismatchedSource(numbersByOwner: Map<Long, Map<Long, Double>>, stitch: List<ChapterUnit>): Long? {
    val suspects = numbersByOwner.filterValues { listsWholeAndParts(it.values) }.keys
    if (suspects.isEmpty()) return null
    val ownerOf = numbersByOwner.flatMap { (owner, numbers) -> numbers.keys.map { it to owner } }.toMap()
    val shared = stitch.groupBy { it.unit }.values
        .map { copies -> copies.sortedBy { it.copyOrder }.mapNotNull { ownerOf[it.chapterId] }.distinct() }
        .filter { it.size > 1 }
    return suspects.firstOrNull { suspect ->
        shared.count { it.first() == suspect } > shared.count { suspect in it && it.first() != suspect }
    }
}

private fun listsWholeAndParts(numbers: Collection<Double>): Boolean {
    val forms = numbers.filter(::isRecognizedChapterNumber).map(::chapterNumberKey).distinct().groupBy { floor(it) }
    val split = forms.count { (whole, shown) -> whole in shown && shown.size > 2 }
    return split >= MIN_CHAPTERS && split >= forms.size * MIN_SHARE
}
