package reikai.domain.chapter

import io.kotest.matchers.ints.shouldBeLessThan
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import reikai.domain.merge.MergedChapterOrder

class ChapterMatchingWorkTest {
    private var comparisons = 0

    private inner class Key(val number: Int) {
        override fun hashCode() = number

        override fun equals(other: Any?): Boolean {
            comparisons++
            return other is Key && number == other.number
        }
    }

    private class Release(val key: Key, val language: String)

    @Test
    fun `overlapping numbers in different languages take a bounded number of key comparisons per release`() {
        val first = List(10_000) { Release(Key(it), "en") }
        val second = List(first.size) { Release(Key(it), "fr") }
        val rows = first + second
        val candidates = ChapterCandidates(
            rows,
            { it.key.number.toDouble() },
            { "Chapter ${it.key.number}" },
            { ChapterMatch(language = it.language) },
            Release::key,
        )
        val order = MergedChapterOrder(
            candidates = candidates,
            numberOf = { it.key.number.toDouble() },
            keyOf = Release::key,
        )
        order.startSource(first)
        first.forEach(order::place)
        order.startSource(second)
        second.forEach { chapter ->
            val position = order.positionOf(chapter)
            if (position < 0) order.defer(chapter) else order.followTo(position, chapter)
        }

        order.result().merged shouldBe rows
        comparisons shouldBeLessThan rows.size * 10
    }
}
