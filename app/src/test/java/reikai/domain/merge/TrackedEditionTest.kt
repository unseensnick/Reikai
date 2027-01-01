package reikai.domain.merge

import io.kotest.matchers.shouldBe
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import reikai.domain.chapter.ChapterMatch

class TrackedEditionTest {

    private class Part(val id: Long, val name: String, val at: Int, val read: Boolean) {
        val match = ChapterMatch(coverage = "45:45:$at:2", language = "en")
    }

    /** Parts 1 and 2 of chapter 45 on the tracked source and on a sibling, where part 2 was read. */
    @ParameterizedTest
    @CsvSource(
        "Ch. 45, Ch. 45, 45",
        "Vol. 5 Ch. 45, Ch. 45, 45",
        "Ch. 45, Vol. 5 Ch. 45, 45",
        "Vol. 5 Ch. 45, Vol. 6 Ch. 45, -1",
    )
    fun `a part read on a sibling counts unless the two name different volumes`(
        tracked: String,
        sibling: String,
        expected: Double,
    ) {
        val own = listOf(Part(1, "$tracked Part 1", 1, read = true), Part(2, "$tracked Part 2", 2, read = false))
        val other = listOf(Part(11, "$sibling Part 1", 1, read = false), Part(12, "$sibling Part 2", 2, read = true))
        val stitch = listOf(ChapterUnit(1, 0, 0), ChapterUnit(11, 0, 1), ChapterUnit(2, 1, 0), ChapterUnit(12, 1, 1))

        val numbers = trackedEdition(
            own, listOf(own, other), stitch, Part::id, Part::id, {
                null
            }, Part::name, { 45.0 }, Part::match, Part::read,
        )

        numbers.trunk.getValue(2L) shouldBe expected
    }
}
