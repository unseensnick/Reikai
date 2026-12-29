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
    @CsvSource("1.5a,1.5", "19a,19.1", "1-2,1.2")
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

    @ParameterizedTest
    @CsvSource(
        "Chapter 6: An Extra Day,6",
        "Chapter 6: A Special Gift,6",
        "Chapter 6: Bonus Stage,6",
        "Chapter 6 A Special Day,6",
        "Bonus,6",
        "Extra,6",
        "(1),6",
        "Chapter 6: Bonus Chapter,-1",
        "Chapter 6: Extra Pages,-1",
        "Chapter 6: Extra Color Pages,-1",
        "Chapter 6: Bonus Character Illustrations,-1",
        "Chapter 6 Bonus,6",
        "Chapter 6: Extra,6",
        "Chapter 6 (1),6",
        "Chapter 6 The Fight (2),6",
        "Chapter 6: Bonus Art,-1",
        "Chapter 6: Side Story Home,-1",
        "Chapter 6: 番外,-1",
        "Chapter 6: 外传 第二章,-1",
        "Chapter 6: 외전,-1",
        "Chapter 6 part 1,-1",
        "Extra 6,-1",
    )
    fun `ordinary titles track while genuine extras and parts wait for confirmation`(name: String, expected: Double) {
        listOf(Release(6.0, ChapterMatch.Empty, name = name)).numbers() shouldBe listOf(expected)
    }

    @ParameterizedTest
    @CsvSource(
        "Chapter 6: The Fight (2),6",
        "Chapter 6: The Fight (2/3),-1",
        "Chapter 6: The Fight Part 2,-1",
        "Chapter 6: The Fight (2) Part 1,-1",
        "[S2] Ep. 5 (ch. 6a),-1",
    )
    fun `a lone subtitle is not proof of partial progress`(name: String, expected: Double) {
        listOf(Release(6.0, ChapterMatch.Empty, name = name)).numbers() shouldBe listOf(expected)
    }

    @ParameterizedTest
    @CsvSource("Chapter 6 Bonus", "Chapter 6: Extra", "Chapter 6 (1)", "Chapter 6 The Fight (2)")
    fun `a second release makes an ambiguous subtitle unsafe to count`(name: String) {
        val chapter = Release(6.0, ChapterMatch.Empty, name = "Chapter 6")
        listOf(chapter, chapter.copy(name = name)).numbers() shouldBe listOf(6.0, -1.0)
    }

    @Test
    fun `repeated subtitle installments cannot each finish a chapter`() {
        val first = Release(6.0, ChapterMatch.Empty, name = "Chapter 6: The Fight (1)")
        val second = first.copy(name = "Chapter 6: The Fight (2)")
        listOf(first, second).numbers() shouldBe listOf(-1.0, -1.0)
    }

    @ParameterizedTest
    @CsvSource("Chapter 8a", "Chapter 8 Part 1", "Special 8")
    fun `a unique user correction supplies the tracker number`(title: String) {
        val release = Release(6.0, ChapterMatch(corrected = true), name = title)
        listOf(release).numbers() shouldBe listOf(6.0)
    }

    @Test
    fun `corrections cannot collapse two parts or complete a confirmed split`() {
        val first = Release(6.0, ChapterMatch(corrected = true), name = "Chapter 8a")
        listOf(first, first.copy(name = "Chapter 8b")).numbers() shouldBe listOf(-1.0, -1.0)
        val confirmed = first.copy(match = first.match.copy(coverage = "6:6:1:2"))
        listOf(confirmed).numbers() shouldBe listOf(-1.0)
    }

    @Test
    fun `a volume reset does not advance a chapter-only service`() {
        listOf(Release(1.0, ChapterMatch(volume = "1")), Release(1.0, ChapterMatch(volume = "2"))).numbers() shouldBe
            listOf(-1.0, -1.0)
    }
}
