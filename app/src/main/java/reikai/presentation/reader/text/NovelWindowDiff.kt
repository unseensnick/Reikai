package reikai.presentation.reader.text

/**
 * The steps that turn the window a renderer holds into the one the model wants, in the order they
 * must run. Dropped chapters go first, then the ones after the chapter being read, then the ones
 * before it: a chapter added above keeps the reader's place only while there is room below to scroll
 * into, and a chapter shorter than the screen has none until the one after it has arrived.
 */
object NovelWindowDiff {

    sealed interface Step {
        val chapterId: Long

        data class Evict(override val chapterId: Long) : Step
        data class Append(override val chapterId: Long) : Step
        data class Prepend(override val chapterId: Long) : Step
    }

    /**
     * Prepends come nearest-first, since each goes on top of the last. A [changed] chapter is drawn again, with
     * every chapter between it and the window's edge, since the renderer only adds at an edge; [anchor], the
     * chapter being read, never is, as redrawing it would lose the reader's place.
     */
    fun plan(
        rendered: List<Long>,
        wanted: List<Long>,
        anchor: Long? = null,
        changed: Set<Long> = emptySet(),
    ): List<Step> {
        val at = rendered.indexOf(anchor)
        val kept = if (at < 0) {
            rendered
        } else {
            val after = rendered.indices.firstOrNull { it > at && rendered[it] in changed } ?: rendered.size
            val before = rendered.indices.lastOrNull { it < at && rendered[it] in changed } ?: -1
            rendered.subList(before + 1, after)
        }
        return rendered.filterNot { it in kept && it in wanted }.map(Step::Evict) +
            wanted.takeLastWhile { it !in kept }.map(Step::Append) +
            wanted.takeWhile { it !in kept }.reversed().map(Step::Prepend)
    }
}
