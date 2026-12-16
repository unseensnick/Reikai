package reikai.translate.page.free

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import reikai.translate.page.image.Box
import reikai.translate.page.image.Raster

class BubbleDetectorTest {

    // One answer on a 100 x 80 page: its label, its box and its score
    @ParameterizedTest(name = "{0}")
    @CsvSource(
        delimiter = '|',
        textBlock = """
        a bubble scored a half                 | 0 | 10, 20, 50.7, 60.2 | 0.5  | 10 20 51 61
        text in a bubble, not a bubble         | 1 | 10, 20, 50, 60     | 0.9  | ''
        text outside a bubble                  | 2 | 10, 20, 50, 60     | 0.9  | ''
        a bubble scored under a half           | 0 | 10, 20, 50, 60     | 0.49 | ''
        a bubble past the page's edge, held    | 0 | -5, 70, 140, 95    | 0.9  | 0 70 100 80
        a bubble of no width                   | 0 | 30, 20, 29, 60     | 0.9  | ''""",
    )
    fun `only a bubble scored a half or more is a bubble, held to the page`(
        case: String,
        label: Long,
        box: String,
        score: Float,
        bubble: String,
    ) {
        val boxes = box.split(",").map { it.trim().toFloat() }.toFloatArray()

        val found = BubbleDetector.bubbles(longArrayOf(label), boxes, floatArrayOf(score), 100, 80)

        found.joinToString { "${it.left} ${it.top} ${it.right} ${it.bottom}" } shouldBe bubble
    }

    @Test
    fun `a page goes to the model red first, each value 0 to 1`() {
        val page = Raster(2, 2, IntArray(4) { 0xFFFF8000.toInt() })
        val area = BubbleDetector.SIDE * BubbleDetector.SIDE

        val input = BubbleDetector.input(page)

        listOf(input[0], input[area], input[2 * area]) shouldBe listOf(1f, 128 / 255f, 0f)
    }
}
