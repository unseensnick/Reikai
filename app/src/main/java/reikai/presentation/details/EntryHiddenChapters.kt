package reikai.presentation.details

/**
 * Shared hidden-chapter view logic for the manga and novel details models, so the "show hidden only
 * while hidden chapters still exist" collapse rule and the dimmed-id computation can't drift. Each model
 * keeps its own chapter type and pipeline integration; these operate over whatever chapter/item type the
 * caller renders, asked what [reikai.domain.chapter.hiddenRows] hides.
 */
data class HiddenChapterView<T>(
    val visible: List<T>,
    val hasHidden: Boolean,
    val showHidden: Boolean,
)

/**
 * Resolve the hidden-chapter view: drop hidden items unless the user is temporarily showing them, and
 * resolve "show hidden" against whether any hidden chapter still exists, so unhiding the last one
 * collapses the mode instead of leaving a stale toggle.
 */
fun <T> resolveHiddenChapterView(
    items: List<T>,
    showHiddenRequested: Boolean,
    isHidden: (T) -> Boolean,
): HiddenChapterView<T> {
    val hasHidden = items.any(isHidden)
    val showHidden = showHiddenRequested && hasHidden
    val visible = if (showHidden || !hasHidden) items else items.filterNot(isHidden)
    return HiddenChapterView(visible, hasHidden, showHidden)
}

/** Ids of the currently-shown hidden rows (for dimming); empty unless hidden chapters are being shown. */
fun <T> hiddenChapterIdsIn(
    displayed: List<T>,
    showHidden: Boolean,
    isHidden: (T) -> Boolean,
    idOf: (T) -> Long,
): Set<Long> = if (showHidden) displayed.filter(isHidden).mapTo(HashSet(), idOf) else emptySet()

/**
 * The chapter a details page opens for a tapped [chapterId]: a [listed] row, else the [resume] pick, which
 * is a hidden chapter the list leaves out when nothing else is unread.
 */
fun <T> chapterToOpen(chapterId: Long, listed: List<T>, resume: T?, idOf: (T) -> Long): T? =
    listed.firstOrNull { idOf(it) == chapterId } ?: resume?.takeIf { idOf(it) == chapterId }
