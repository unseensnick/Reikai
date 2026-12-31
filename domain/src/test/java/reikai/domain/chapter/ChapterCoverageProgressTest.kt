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

    @ParameterizedTest
    @CsvSource(
        "Part 1,Part 2,45",
        "Part I,Part II,45",
        "(1/2),(2/2),45",
        "Part 1 of 3,Part 2 of 3,-1",
        "Part 1,Part 3,-1",
        "Part 1 of 2,Part 2 of 3,-1",
    )
    fun `listed parts advance only as a complete set`(first: String, second: String, expected: Double) {
        val start = Release(45.1, ChapterMatch.Empty, name = "Chapter 45 $first")
        val end = Release(45.2, ChapterMatch.Empty, name = "Chapter 45 $second")
        listOf(start, end.copy(read = false)).numbers() shouldBe listOf(-1.0, -1.0)
        listOf(start, end).numbers() shouldBe listOf(expected, expected)
    }

    @Test
    fun `reading the first part of 46 reports started 45 while 46 remains incomplete`() {
        val first = Release(45.0, ChapterMatch.Empty, name = "Chapter 45 Part 1")
        val last = first.copy(name = "Chapter 45 Part 2", read = false)
        val next = Release(46.0, ChapterMatch.Empty, name = "Chapter 46 Part 1 of 2")
        listOf(next, last, first).numbers() shouldBe listOf(45.0, -1.0, 45.0)
    }

    @ParameterizedTest
    @CsvSource("Chapter 45-46,46", "Chapter 45-999999,-1", "Chapter 45: 50-60,-1")
    fun `a read numbered range advances through its bounded end`(title: String, expected: Double) {
        val span = Release(45.0, ChapterMatch.Empty, name = title)
        listOf(span.copy(read = false), span).numbers() shouldBe listOf(-1.0, expected)
    }

    @Test
    fun `consecutive ranges still count when their dashes became decimal points`() {
        val first = Release(45.46, ChapterMatch.Empty, name = "Chapter 45-46")
        val next = Release(47.48, ChapterMatch.Empty, name = "Chapter 47-48", read = false)
        listOf(first, next).numbers() shouldBe listOf(46.0, -1.0)
    }

    @Test
    fun `continuous source numbers track across volumes even if the chapter labels restart`() {
        val first = Release(1.0, ChapterMatch.Empty, name = "Vol 1 Chapter 1")
        val next = Release(21.0, ChapterMatch.Empty, name = "Vol 2 Chapter 1")
        listOf(first, next).numbers() shouldBe listOf(1.0, 21.0)
    }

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
        "Chapter 6: The Fight Part 2,6",
        "Chapter 6: Score 3-5,6",
        "Chapter 6: Summer 2024-2025,6",
        "Chapter 6: Score 6-9,6",
        "Chapter 6: The Fight Part 2 of 3,-1",
        "Chapter 6 Part 2,-1",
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
    fun `a lone subtitle part tracks the written chapter even after an earlier split`() {
        val early = Release(5.0, ChapterMatch.Empty, name = "Chapter 5 Part 1")
        val subtitle = Release(6.0, ChapterMatch.Empty, name = "Chapter 6: War Part 2")
        listOf(early, subtitle).numbers() shouldBe listOf(-1.0, 6.0)
        listOf(subtitle.copy(number = 6.2)).numbers() shouldBe listOf(6.0)
    }

    @Test
    fun `repeated explicit installments in subtitles still require the complete set`() {
        val first = Release(6.1, ChapterMatch.Empty, name = "Chapter 6: War Part 1")
        val second = Release(6.2, ChapterMatch.Empty, name = "Chapter 6: War Part 2")
        listOf(first, second.copy(read = false)).numbers() shouldBe listOf(-1.0, -1.0)
        listOf(first, second).numbers() shouldBe listOf(6.0, 6.0)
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
