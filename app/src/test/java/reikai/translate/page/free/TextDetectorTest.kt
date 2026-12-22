package reikai.translate.page.free

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import reikai.translate.TranslationPlanning
import reikai.translate.page.StripTiles
import reikai.translate.page.image.Box
import reikai.translate.page.image.Raster

class TextDetectorTest {

    /** A pixel the model is a quarter sure of is text only when Find text is set to More. */
    @ParameterizedTest(name = "{0}: text {1}")
    @CsvSource("less, false", "normal, false", "more, true")
    fun `Find text decides how sure the model must be that a pixel is lettering`(choice: String, text: Boolean) {
        val threshold = TranslationPlanning.FIND_TEXT.getValue(choice)

        TextDetector.core(floatArrayOf(0.25f), 1, 1, 1, 1, threshold).single() shouldBe text
    }

    /** The model is run once per raster, so the count is the behaviour: each run holds the phone for a whole tile. */
    @Test
    fun `a strip tile's read window goes to the text detector once, whole, cut by StripTiles alone`() {
        // Ink on every row but for a white gutter near the end of each two-width reach, so the tiles run long
        val strip = Raster(100, 1000, IntArray(100 * 1000) { if (it / 100 % 190 >= 185 || it % 2 == 0) -1 else BLACK })
        val windows = StripTiles.rows(strip).map { StripTiles.readRows(it, strip.width, strip.height) }
        val read = mutableListOf<Int>()
        val detect = TextDetector.detecting({
            read += it.height
            BooleanArray(it.argb.size)
        }) { emptyList() }

        val _ = windows.map { detect(strip.rows(it)) }

        read shouldBe windows.map { it.count() }
    }

    @Test
    fun `a detection is one page's lettering, its lines and its bubbles`() {
        val page = Raster(40, 20, IntArray(40 * 20))
        val core = BooleanArray(40 * 20) { it % 40 in 4 until 30 && it / 40 in 5 until 10 }
        val bubble = Box(2, 2, 34, 16)

        val found = TextDetector.detecting({ core }) { listOf(bubble) }(page)

        found.core shouldBe core
        found.lines shouldBe listOf(Box(4, 5, 30, 10))
        found.bubbles shouldBe listOf(bubble)
    }

    private companion object {
        const val BLACK = 0xFF000000.toInt()
    }
}
