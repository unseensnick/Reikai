package reikai.domain.merge

import io.kotest.matchers.shouldBe
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import reikai.domain.merge.MergedChapterUnitRepository.StoredUnit

/**
 * Which hidden chapters a restitch brings back, one line per way rows can meet. Rows are split by "/", a row's copies
 * listed best first; a capital is a copy the user hid, and one after "-" is a copy an excluded scanlator keeps out.
 */
class JoinedHiddenRowsTest {

    @ParameterizedTest(name = "{0}")
    @CsvSource(
        delimiter = '|',
        value = [
            "a hidden row joins a seen one, hidden first        | A / b       | a b     | a",
            "a hidden row joins a seen one, seen first          | a / B       | a b     | b",
            "every copy of the hidden row comes back            | A B / c     | a b c   | a b",
            "one of three joined rows was hidden                | A / b / c   | a b c   | a",
            "two of three joined rows were hidden               | A / B / c   | a b c   | a b",
            "two hidden rows join                               | A / B       | a b     | ''",
            "two seen rows join                                 | a / b       | a b     | ''",
            "hidden under its chip where it leads the row       | A b / c     | a b c   | a",
            "hidden under its chip where it does not lead       | a B / c     | a b c   | ''",
            "a new copy of a hidden chapter arrives             | A           | a b     | ''",
            "a new copy comes to lead a hidden chapter          | A           | b a     | ''",
            "a new copy brings a hidden and a seen row together | A / b       | a c b   | a",
            "nothing was stored before                          | ''          | a b     | ''",
            "a row hidden whole is restitched as it was         | A B / c     | a b / c | ''",
            "a hidden row splits                                | A B         | a / b   | ''",
            "a hidden row's copies split and one joins          | A B / c     | a / b c | b",
            "a seen chapter stays listed, its copy moves        | A / b c     | a c / b | ''",
            "the hidden chapter was dropped by the restitch     | A / b       | b       | ''",
            "a row an excluded scanlator kept out was not seen  | A / -b      | a b     | ''",
            "the copy listed stands for an excluded better one  | -A b / C    | a b c   | c",
        ],
    )
    @Suppress("UNUSED_PARAMETER") // The runner names the case by it
    fun `a hidden row joined to one the user saw is shown`(case: String, before: String, after: String, shown: String) {
        val hidden = before.filter { it.isUpperCase() }.map { "$SOURCE|${it.lowercase()}" }.toSet()

        val keys = keysJoinedToSeen(stored(before), restitched(after), hidden + "other|x")

        keys shouldBe shown.split(' ').filter { it.isNotEmpty() }.map { "$SOURCE|$it" }.toSet()
        // Asked again of the same rows, as after a stitch that was never stored
        keysJoinedToSeen(stored(before), restitched(after), hidden - keys) shouldBe emptySet()
    }

    private fun rows(text: String) = text.split('/').map { row -> row.trim().split(' ').filter { it.isNotEmpty() } }

    private fun stored(text: String) = rows(text).flatMapIndexed { unit, row ->
        row.mapIndexed { order, copy ->
            val url = copy.last().lowercase()
            StoredCopy(
                ChapterUnit(url.single().code.toLong(), unit, order),
                SOURCE,
                url,
                isListed = copy.first() != '-',
            )
        }
    }

    private fun restitched(text: String) = rows(text).flatMapIndexed { unit, row ->
        row.mapIndexed { order, copy -> StoredUnit(copy.single().code.toLong(), unit, order, copy, 0.0, 0L) }
    }

    private companion object {
        const val SOURCE = "source"
    }
}
