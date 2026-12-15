package reikai.translate.page.erase

import io.kotest.matchers.shouldBe
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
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
}
