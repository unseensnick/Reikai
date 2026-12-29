package reikai.domain.chapter

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource

class ChapterCoverageProgressTest {
    private data class Release(
        val number: Double,
        val match: ChapterMatch,
        val read: Boolean = true,
        val name: String = "Chapter $number",
    )

    private fun List<Release>.numbers() = trackingNumbers(Release::name, Release::number, Release::match, Release::read)

    private fun part(at: Int, total: Int = 3, language: String = "en", read: Boolean = true) =
        Release(45.0, ChapterMatch(coverage = "45:45:$at:$total", language = language), read)

    @Test
    fun `finishing 46 does not close a missing part of 45`() {
        val early = listOf(part(1), part(3), Release(46.0, ChapterMatch.Empty))
        early.numbers() shouldBe listOf(-1.0, -1.0, 46.0)
    }

    @Test
    fun `mixed editions complete a known set once every required part was read`() {
        listOf(part(1), part(3), part(2), part(2, read = false)).numbers() shouldBe listOf(45.0, 45.0, 45.0, -1.0)
    }

    @Test
    fun `a newly discovered fourth part keeps a previously complete three part set off the tracker`() {
        listOf(part(1), part(2), part(3), part(4, total = 4)).numbers() shouldBe List(4) { -1.0 }
    }

    @Test
    fun `translation languages do not supply missing parts for each other`() {
        listOf(part(1), part(2, language = "de"), part(3)).numbers() shouldBe List(3) { -1.0 }
    }

    @Test
    fun `only a finished combined release advances to its end`() {
        val both = Release(45.0, ChapterMatch(coverage = "45:46:1:1"))
        listOf(both.copy(read = false), both).numbers() shouldBe listOf(-1.0, 46.0)
    }

    @ParameterizedTest
    @CsvSource("1.5a,1.5", "19a,19.1", "1-2,1.2", "3 (1),3")
    fun `an unconfirmed label has no reversible tracker number`(label: String, number: Double) {
        listOf(Release(number, ChapterMatch.Empty, name = "Chapter $label")).numbers() shouldBe listOf(-1.0)
    }

    @ParameterizedTest
    @CsvSource("Vol. 1 - 004,4", "Season 1 - 004,4", "Vol. 1 - 004-006,-1", "4 - 5,-1")
    fun `a volume separator does not start a chapter range`(name: String, expected: Double) {
        listOf(Release(4.0, ChapterMatch.Empty, name = name)).numbers() shouldBe listOf(expected)
    }

    @Test
    fun `a combined release cannot cross a repeated number in another volume`() {
        val both = Release(45.0, ChapterMatch(volume = "1", coverage = "45:46:1:1"))
        listOf(both, Release(46.0, ChapterMatch(volume = "2"))).numbers() shouldBe listOf(-1.0, -1.0)
    }

    @Test
    fun `a volume reset does not advance a chapter-only service`() {
        listOf(Release(1.0, ChapterMatch(volume = "1")), Release(1.0, ChapterMatch(volume = "2"))).numbers() shouldBe
            listOf(-1.0, -1.0)
    }
}
