package reikai.translate.page.letter

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import reikai.translate.page.PageBox
import reikai.translate.page.PageRegion
import reikai.translate.page.erase.Letter
import reikai.translate.page.image.Box

class WordedLettersTest {

    // Regions a series respells "Leon" as "Alexandrina" in, the lettering finding the lines of [cramped] cramped
    private fun worded(
        regions: List<PageRegion>,
        cramped: Set<String>,
        from: List<List<Int>>,
        ownSize: Boolean = false,
    ): WordedLetters {
        val spelled = { region: PageRegion ->
            region.copy(lettering = region.lettering.replace("Leon", "Alexandrina"))
        }
        val letters = from.map { places ->
            val words = places.joinToString(" ") { spelled(regions[it]).lettering }
            Letter(words, Box(0, 0, 1, 1), 0.0, 0.0, 1, 0, 1.0, ownSize = ownSize, from = places)
        }
        return WordedLetters(letters, regions, spelled) { laid ->
            Lettering.Laid(
                laid.map { LetterLine(it.lettering, 0.0, 0.0, 1, outlined = false) },
                // As [Lettering.laid] reports them: never a letter of several regions
                laid.filter { it.lettering in cramped }.mapNotNull { it.from.singleOrNull() },
            )
        }
    }

    private fun region(lettering: String, shorter: String? = null, keptWords: Boolean = false) = PageRegion(
        PageBox(0f, 0f, 1f, 1f),
        "",
        lettering,
        letterBox = null,
        keptWords = keptWords,
        shorter = shorter,
    )

    @ParameterizedTest(name = "{0}")
    @CsvSource(
        delimiter = '|',
        value = [
            "neither cramped                    | ''                  | ''    | ''    | Alexandrina came | ''",
            "both, one kept                     | both                | Leon! | ''    | Alexandrina!     | ''",
            "both, one asked for                | both                | ''    | Leon! | Alexandrina!     | Leon came",
            "both, nothing shorter              | both                | ''    | ''    | Alexandrina came | Leon came",
            "the spelling alone                 | Alexandrina came    | ''    | ''    | Leon came        | ''",
            "the spelling alone, one kept       | Alexandrina came    | Leon! | ''    | Alexandrina!     | ''",
            "the engine's alone, one asked for  | Leon came           | ''    | Leon! | Alexandrina came | Leon came",
        ],
    )
    fun `a cramped line takes its shorter English, else the engine's spelling where that fits`(
        case: String,
        cramped: String,
        kept: String,
        answer: String,
        drawn: String,
        asked: String,
    ) {
        val lines = if (cramped == "both") setOf("Leon came", "Alexandrina came") else setOf(cramped)
        val worded = worded(listOf(region("Leon came", kept.ifEmpty { null })), lines, listOf(listOf(0)))
        val shorter = answer.ifEmpty { null }?.let { mapOf("Leon came" to it) }.orEmpty()

        (worded.lines(shorter).map { it.text } to worded.cramped) shouldBe
            (listOf(drawn) to listOf(asked).filter { it.isNotEmpty() })
    }

    // Its full line has the name as often as a word, so is left, and its page is keyed as in a series alone
    @Test
    fun `shorter English is left as answered where its line's spelling is`() {
        val spelled = { region: PageRegion ->
            region.copy(lettering = if (region.lettering == "Leon!") "Alexandrina!" else region.lettering)
        }
        val letter = Letter("Leon, Leon", Box(0, 0, 1, 1), 0.0, 0.0, 1, 0, 1.0, from = listOf(0))
        val worded = WordedLetters(listOf(letter), listOf(region("Leon, Leon", shorter = "Leon!")), spelled) { laid ->
            Lettering.Laid(laid.map { LetterLine(it.lettering, 0.0, 0.0, 1, outlined = false) }, listOf(0))
        }

        worded.lines(emptyMap()).map { it.text } shouldBe listOf("Leon!")
    }

    @ParameterizedTest(name = "kept words {0}")
    @CsvSource("true, 0", "false, 1")
    fun `words an earlier read settled are asked nothing about`(keptWords: Boolean, asked: Int) {
        val worded = worded(listOf(region("Boom", keptWords = keptWords)), setOf("Boom"), listOf(listOf(0)))

        worded.cramped.size shouldBe asked
    }

    // Laid beside the others in the engine's own words, as in a series alone, since they share a size
    @ParameterizedTest(name = "{0}")
    @CsvSource(
        delimiter = '|',
        value = [
            "of one region  | 0   | false | Leon",
            "of two regions | 0;1 | false | Leon came",
            "a name plate's | 0   | true  | Alexandrina",
        ],
    )
    fun `each letter is laid in the engine's own words`(case: String, from: String, ownSize: Boolean, own: String) {
        val laid = mutableListOf<String>()
        val regions = listOf(region("Leon"), region(" came "))
        val spelled = { region: PageRegion -> region.copy(lettering = region.lettering.replace("Leon", "Alexandrina")) }
        val places = from.split(";").map(String::toInt)
        val words = places.joinToString(" ") { spelled(regions[it]).lettering.trim() }
        val letter = Letter(words, Box(0, 0, 1, 1), 0.0, 0.0, 1, 0, 1.0, ownSize = ownSize, from = places)

        val _ = WordedLetters(listOf(letter), regions, spelled) { letters ->
            laid += letters.map { it.lettering }
            Lettering.Laid(emptyList(), emptyList())
        }

        laid.last() shouldBe own
    }
}
