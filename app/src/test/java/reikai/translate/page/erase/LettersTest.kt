package reikai.translate.page.erase

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import reikai.translate.page.PageBox
import reikai.translate.page.PageRegion
import reikai.translate.page.image.Box
import reikai.translate.page.image.MaskOps
import reikai.translate.page.image.TextBlocks

class LettersTest {

    @ParameterizedTest(name = "rows {0} and {1} px high: {2} letters")
    @CsvSource("30, 20, 2", "12, 12, 1", "21, 20, 1")
    fun `a bubble's lines split into a plate's own lines only when their sizes differ`(
        first: Int,
        second: Int,
        letters: Int,
    ) {
        val lines = listOf(Box(100, 100, 300, 100 + first), Box(100, 140, 260, 140 + second))
        val parts = MaskOps.components(TextBlocks.coreOf(lines, 400, 400), eight = true)
        val plate = Letter("TOSHIKI\n8 years old", Box(90, 90, 310, 170), 200.0, 130.0, 1, 0, 20.0)

        Letters.arranged(listOf(plate), parts).size shouldBe letters
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(
        delimiter = '|',
        textBlock = """
        cramped, a shorter answer | 4   | 4 |    | Hi there | Hi there
        cramped, one kept         | 4   | 4 | Hi |          | Hi
        cramped, one kept before  | 4   | 4 | Hi | Hi there | Hi
        cramped, no answer        | 4   | 4 |    |          | Hello there, how are you
        not cramped               | 4   | 3 | Hi | Hi there | Hello there, how are you
        joined from two regions   | 4;5 | 4 | Hi | Hi there | Hello there, how are you""",
    )
    fun `only a cramped region's own letter takes its shorter english`(
        case: String,
        from: String,
        cramped: Int,
        kept: String?,
        answer: String?,
        lettered: String,
    ) {
        val long = "Hello there, how are you"
        val letter = Letter(long, Box(0, 0, 10, 10), 5.0, 5.0, 1, 0, 20.0, from = from.split(';').map(String::toInt))
        val regions = List(6) { PageRegion(PageBox(0f, 0f, 1f, 1f), "", long, letterBox = null, shorter = kept) }
        val shorter = listOfNotNull(answer?.let { long to it }).toMap()

        Letters.shortened(listOf(letter), listOf(cramped), regions, shorter).single().lettering shouldBe lettered
    }

    @Test
    fun `only the english of a cramped region's own letter is asked to be shorter`() {
        fun letter(
            text: String,
            vararg from: Int,
        ) = Letter(text, Box(0, 0, 10, 10), 5.0, 5.0, 1, 0, 20.0, from = from.toList())
        val letters =
            listOf(
                letter("cramped", 1),
                letter("roomy", 2),
                letter("joined", 1, 3),
                letter("kept words", 4),
                letter("kept", 5),
            )
        val regions = List(6) {
            val short = "Hi".takeIf { _ -> it == 5 }
            PageRegion(PageBox(0f, 0f, 1f, 1f), "", "", letterBox = null, keptWords = it == 4, shorter = short)
        }

        Letters.crampedEnglish(letters, listOf(1, 3, 4, 5), regions) shouldBe listOf("cramped")
    }

    @Test
    fun `a caption's columns joined into one letter stay a caption`() {
        val parts = MaskOps.components(TextBlocks.coreOf(emptyList(), 400, 400), eight = true)
        val right = Letter("first", Box(200, 100, 220, 200), 210.0, 150.0, 1, 0, 20.0, caption = true)
        val left = Letter("second", Box(170, 100, 190, 200), 180.0, 150.0, 1, 0, 20.0, caption = true)

        Letters.arranged(listOf(right, left), parts).single().caption shouldBe true
    }
}
