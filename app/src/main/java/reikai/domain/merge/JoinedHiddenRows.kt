package reikai.domain.merge

import reikai.domain.chapter.hiddenChapterKey

/**
 * The keys to unhide as [restitched] replaces the [stored] rows of a group: where a row the user saw under All joins
 * one they had hidden, the hidden one's copies, or the chapter they saw would go with it. A row was seen or hidden as
 * the copy the list showed for it was, so it is that copy's new row it joins. A chapter no stored row holds has just
 * arrived and says nothing, so a new source's copy of a hidden chapter does not bring it back.
 */
fun keysJoinedToSeen(
    stored: List<StoredCopy>,
    restitched: List<MergedChapterUnitRepository.StoredUnit>,
    hidden: Set<String>,
): Set<String> {
    val shown = stored.filter { it.isListed }.groupBy { it.copy.unit }
        .mapValues { (_, copies) -> copies.minBy { it.copy.copyOrder } }
    val hiddenRows = shown.filterValues { it.hiddenKey in hidden }.keys
    val seen = shown.values.filter { it.hiddenKey !in hidden }.mapTo(HashSet()) { it.copy.chapterId }
    val newRow = restitched.associate { it.chapterId to it.unit }
    val rowsWithSeen = seen.mapNotNullTo(HashSet()) { newRow[it] }
    return stored.filter { it.copy.unit in hiddenRows && newRow[it.copy.chapterId] in rowsWithSeen }
        .mapTo(HashSet()) { it.hiddenKey } intersect hidden
}

private val StoredCopy.hiddenKey get() = hiddenChapterKey(ownerSource, chapterUrl)
