package reikai.domain.novel

import kotlin.math.abs

/** Where each title stands in the [lists] of a merged group's sources, one list a source. */
internal class TitlePlaces<T>(
    lists: List<List<T>>,
    private val titleOf: (T) -> Any?,
    private val isOneChapter: (T, T) -> Boolean,
) {
    private class Place<T>(val source: Int, val at: Int, val chapter: T)

    private val byTitle = lists.flatMapIndexed { source, chapters ->
        chapters.mapIndexed { at, chapter -> titleOf(chapter) to Place(source, at, chapter) }
    }.groupBy({ it.first }, { it.second })

    /** One answer per pair of titles: a source may reuse one for thousands of chapters, and each of them asks. */
    private val known = HashMap<Pair<Any?, Any?>, Boolean>()

    /** Whether one source lists both titles near each other as two chapters. Further apart one may be reused,
     *  misspelled once, and a source may list one chapter twice, which [isOneChapter] tells. */
    fun areTwo(a: T, b: T): Boolean {
        val titles = titleOf(a) to titleOf(b)
        // A title used twice says nothing about its other spellings.
        if (titles.first == titles.second) return false
        return known.getOrPut(titles) {
            byTitle[titles.first].orEmpty().any { one ->
                byTitle[titles.second].orEmpty().any {
                    it.source == one.source && abs(it.at - one.at) <= NEAR && !isOneChapter(it.chapter, one.chapter)
                }
            }
        }
    }

    private companion object {
        // Measured on the 100 chapters this joins in real merged novels: 40 costs none of them, no limit five.
        const val NEAR = 40
    }
}
