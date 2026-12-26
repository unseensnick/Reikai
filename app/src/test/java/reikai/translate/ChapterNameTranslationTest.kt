package reikai.translate

import io.kotest.matchers.shouldBe
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource

class ChapterNameTranslationTest {

    // A name wrongly left as it is would never be translated, so only what is certain is
    @ParameterizedTest(name = "{0} into {1}: {2}")
    @CsvSource(
        delimiter = '|',
        value = [
            "12 | en | true",
            "#3 | es | true",
            "１２．５ | ja | true",
            "Chapter 1 | en | true",
            "Chapter 1 | en-GB | true",
            "chapter 12 | en | true",
            "Ch. 12.5 | en | true",
            "Ch.7 | en | true",
            "Vol. 2 Chapter 7 | en | true",
            "Vol.2 Ch.7 | en | true",
            "Episode 3 | en | true",
            "Ep 3 | en | true",
            "Part 2 | en | true",
            "Volume 1 | en | true",
            // A label is English, so any other language has its own
            "Chapter 1 | es | false",
            "Chapter 1 | fr | false",
            "Chapter 1 | vi | false",
            "Chapter 1 | uk | false",
            "Chapter 1 | ja | false",
            // More than a label holds words, in whichever language
            "Chapter 5: The Encounter | en | false",
            "Chapter 5: The Encounter | es | false",
            "Dai 1-wa: Deai | en | false",
            "Dai 1-wa | en | false",
            "Deai | en | false",
            "Chapitre 1 | en | false",
            "Tập 3 | en | false",
            "Розділ 1 | uk | false",
            "Chapter | en | false",
            "Chapter One | en | false",
            "3rd Part 2 | en | false",
            "Chapter 1 出会い | en | false",
            "第1話 | en | false",
            "𠮟 | en | false",
        ],
    )
    fun `a name is left as it is only with no letters, or into English as a bare label`(
        name: String,
        to: String,
        left: Boolean,
    ) {
        ChapterNameTranslation.nothingToTranslate(name, to) shouldBe left
    }

    // A number read wrong would send the reader to another chapter
    @ParameterizedTest(name = "{0} into {1}: {2}")
    @CsvSource(
        delimiter = '|',
        value = [
            "2화 | en | Episode 2",
            "제2화 | en-GB | Episode 2",
            "제 12 장 | en | Chapter 12",
            "3회 | en | Episode 3",
            "1권 3화 | en | Volume 1 Episode 3",
            "제1부 제2화 | en | Part 1 Episode 2",
            "第1話 | en | Episode 1",
            "第１２．５话 | en | Episode 12.5",
            "第1巻 第3話 | en | Volume 1 Episode 3",
            "第7章 | en | Chapter 7",
            "第3回 | en | Episode 3",
            "第2部 | en | Part 2",
            // Three times, or two of something
            "3回 | en |",
            "2部 | en |",
            // More than a number
            "2화 서윤 | en |",
            "2화 (완) | en |",
            "외전 2화 | en |",
            "第1話「起業」 | en |",
            "第一話 | en |",
            "2-3화 | en |",
            // Two numbers, not one
            "2 13화 | en |",
            "2　13화 | en |",
            "3. 5화 | en |",
            "3²화 | en |",
            "2 | en |",
            "Chapter 2 | en |",
            // Any other language has words of its own
            "2화 | es |",
            "第1話 | ko |",
        ],
    )
    fun `a name that is only a number is written without an engine, into English alone`(
        name: String,
        to: String,
        label: String?,
    ) {
        ChapterNameTranslation.label(name, to) shouldBe label
    }
}
