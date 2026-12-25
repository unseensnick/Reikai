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
}
