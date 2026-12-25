package reikai.translate.page.free

import io.kotest.assertions.assertSoftly
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import reikai.translate.TranslationPlanning
import reikai.translate.page.StripTiles
import reikai.translate.page.image.Box
import reikai.translate.page.image.Raster

class TextDetectorTest {

    @ParameterizedTest(name = "{0}: lettering from {1} sure")
    @CsvSource("less, 0.45", "normal, 0.35", "more, 0.25")
    fun `Find text decides how sure the model must be that a pixel is lettering`(choice: String, faintest: Float) {
        val sure = floatArrayOf(0.15f, 0.25f, 0.35f, 0.45f)

        val core = TextDetector.core(sure, 4, 1, 4, 1, TranslationPlanning.FIND_TEXT.getValue(choice))

        sure.filterIndexed { at, _ -> core[at] }.min() shouldBe faintest
    }

    /**
     * The detector's own path with only its model stood in for, so the count it runs at is what is pinned: a strip
     * tile's read window takes one run, or two once it is over two widths tall, as many as before StripTiles cut it,
     * every row of it found. No narrower cut was shown to find more text, and each run holds the phone for a tile.
     */
    @ParameterizedTest(name = "{0} wide")
    @CsvSource("800", "1200", "1500")
    fun `a strip tile's read window takes one detector run, or two past two widths, every row found`(wide: Int) {
        // Ink on every row but for a white gutter near the end of each two-width reach, so the tiles run long
        val gutter = 19 * wide / 10
        val strip = Raster(
            wide,
            8000,
            IntArray(wide * 8000) {
                if (it / wide % gutter >= gutter - 40 ||
                    it % 2 == 0
                ) {
                    -1
                } else {
                    INK
                }
            },
        )
        val windows = StripTiles.rows(strip).map { StripTiles.readRows(it, strip.width, strip.height) }
        val runs = mutableListOf<Int>()
        val detect = TextDetector({ _, w, h ->
            runs += h
            FloatArray(w * h) { 1f } to longArrayOf(1, 1, h.toLong(), w.toLong())
        }, TextDetector.THRESHOLD).detecting { emptyList() }

        val found = windows.map { detect(strip.rows(it)) }

        assertSoftly {
            windows.any { it.count() > 2 * wide } shouldBe true
            runs.size shouldBe windows.sumOf { if (it.count() > 2 * wide) 2 else 1 }
            found.all { detection -> detection.core.all { it } } shouldBe true
        }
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
        const val INK = 0xFF000000.toInt()
    }
}
