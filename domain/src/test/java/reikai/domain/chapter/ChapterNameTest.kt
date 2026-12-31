package reikai.domain.chapter

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvFileSource
import org.junit.jupiter.params.provider.CsvSource

/**
 * Names from real chapter lists with the reading each should get, written down before the reader was changed to
 * give it. "-" is what the name does not say, "?" what it leaves unsure.
 */
class ChapterNameTest {

    @ParameterizedTest(name = "{0}")
    @CsvFileSource(resources = ["/chapter-names.tsv"], delimiter = '\t', numLinesToSkip = 1, quoteCharacter = '\u0000')
    fun `a real name reads as what it says`(
        name: String,
        volume: String,
        chapter: String,
        part: String,
        range: String,
        kind: String,
    ) {
        val label = WrittenLabel(name)
        val shape = label.shape?.split(':')
        listOf(
            label.volume?.toString()?.removeSuffix(".0") ?: "-",
            if (label.unsure) "?" else label.number?.replace(Regex("""\.0(?=\D|$)"""), "") ?: "-",
            shape?.takeIf { it[0] == "part" && !label.inTitle }?.get(1) ?: "-",
            shape?.takeIf { it[0] == "range" }?.let { if (isLooseSpan(name)) "?" else it[2] } ?: "-",
            if (label.extra) "extra" else "chapter",
        ) shouldBe listOf(volume, chapter, part, range, kind)
    }

    @ParameterizedTest
    @CsvSource("1.00 C, 1.00", "1.00 C, 1.00 D", "1-2.Dream, Chapter 1", "Kaiju No. 8 13, Chapter 13", "E.1, Chapter 1")
    fun `an unsure name is no other chapter and tells the tracker nothing`(name: String, other: String) {
        val unsure = ChapterIdentity(name, 1.0, ChapterMatch.Empty)
        val sure = ChapterIdentity(other, 1.0, ChapterMatch.Empty)

        unsure.compatible(sure) shouldBe false
        sure.compatible(unsure) shouldBe false
        unsure.compatible(ChapterIdentity(name, 2.0, ChapterMatch.Empty)) shouldBe true
        listOf(name).trackingNumbers({ it }, { 1.0 }, { ChapterMatch.Empty }, { true }) shouldBe listOf(-1.0)
    }

    @Test
    fun `the reader's own number settles an unsure name`() {
        val match = ChapterMatch(exactNumber = "13", corrected = true)
        val corrected = ChapterIdentity("Kaiju No. 8 13", 13.0, match)

        corrected.compatible(ChapterIdentity("Chapter 13", 13.0, ChapterMatch.Empty)) shouldBe true
        listOf("Kaiju No. 8 13").trackingNumbers({ it }, { 13.0 }, { match }, { true }) shouldBe listOf(13.0)
    }
}
