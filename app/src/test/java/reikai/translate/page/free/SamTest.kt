package reikai.translate.page.free

import io.kotest.matchers.floats.plusOrMinus
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import reikai.translate.page.image.Box
import reikai.translate.page.image.Point
import reikai.translate.page.image.Raster

/** What SAM is given and how its masks are chosen, the parts that run without the model. */
class SamTest {

    @Test
    fun `the page goes in red first, each channel normalised by its own mean`() {
        val red = Raster(8, 8, IntArray(64) { 0xFFFF0000.toInt() })

        val input = Sam.input(red)

        input[0] shouldBe ((1f - 0.485f) / 0.229f plusOrMinus 1e-5f)
        input[2 * Sam.SIZE * Sam.SIZE] shouldBe ((0f - 0.406f) / 0.225f plusOrMinus 1e-5f)
    }

    @Test
    fun `a box prompt is scaled into SAM's square and carries no point`() {
        val prompt = Sam.Prompt.box(Box(100, 50, 300, 150), width = 400, height = 200)

        prompt.box.toList() shouldBe listOf(256f, 256f, 768f, 768f)
        prompt.points.size shouldBe 0
    }

    @Test
    fun `a point prompt is scaled into SAM's square and carries no box`() {
        val prompt = Sam.Prompt.point(Point(200, 50), width = 400, height = 200)

        prompt.points.toList() shouldBe listOf(512f, 256f)
        prompt.box.size shouldBe 0
    }

    @Test
    fun `each mask's logits are brought to the page and cut at zero`() {
        // two 2 x 2 masks: the first barely positive on its left column, the second nowhere; on the 4 x 4 page the
        // first column alone stays above zero
        val logits = floatArrayOf(0.5f, -5f, 0.5f, -5f, -1f, -1f, -1f, -1f)

        val decoded = Sam.Logits(logits, longArrayOf(1, 1, 2, 2, 2), width = 4, height = 4)
        val masks = List(decoded.count) { decoded.mask(it) }

        masks.map { mask -> mask.count { it } } shouldBe listOf(4, 0)
    }

    @ParameterizedTest(name = "under {0} px: the {1} px mask")
    @CsvSource("6, 5", "1, 9")
    fun `a point's mask is the largest under the limit, else the largest of all`(limit: Float, size: Int) {
        // The largest first, so a mask that fits has to displace one that does not
        val masks = listOf(9, 5, 2).map { n -> BooleanArray(9) { it < n } }

        Sam.largestBelow(masks.asSequence(), limit).count { it } shouldBe size
    }
}
