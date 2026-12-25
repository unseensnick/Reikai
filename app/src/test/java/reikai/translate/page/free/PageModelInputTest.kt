package reikai.translate.page.free

import io.kotest.assertions.assertSoftly
import io.kotest.matchers.collections.shouldContainOnly
import io.kotest.matchers.floats.plusOrMinus
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import reikai.translate.page.image.Box
import reikai.translate.page.image.Raster

/** What the phone models are given and what is made of their answers, the parts that run without the models. */
class PageModelInputTest {

    @ParameterizedTest(name = "{0} x {1} -> {2} x {3}")
    @CsvSource("1000, 3000, 512, 1536", "100, 50, 96, 32", "20, 20, 32, 32")
    fun `the detector sees the page shrunk to 1536 at most, each side a multiple of 32`(
        width: Int,
        height: Int,
        w: Int,
        h: Int,
    ) {
        TextDetector.inputSize(width, height) shouldBe (w to h)
    }

    @Test
    fun `the detector's planes come blue first, each normalised by its own channel's mean`() {
        val blue = Raster(32, 32, IntArray(32 * 32) { 0xFF0000FF.toInt() })

        val input = TextDetector.input(blue, 32, 32)

        input[0] shouldBe ((1f - 0.485f) / 0.229f plusOrMinus 1e-5f)
        input[2 * 32 * 32] shouldBe ((0f - 0.406f) / 0.225f plusOrMinus 1e-5f)
    }

    @Test
    fun `the detector's map is scaled up to the page, specks dropped`() {
        // a line at x 2..9, y 2..5 of the map, and a one-pixel speck at (14, 14)
        val prob = FloatArray(16 * 16) {
            val line = it % 16 in 2 until 10 && it / 16 in 2 until 6
            if (line || it == 14 * 16 + 14) 0.9f else 0f
        }

        TextDetector.lines(TextDetector.core(prob, 16, 16, 32, 32, TextDetector.THRESHOLD), 32, 32) shouldBe
            listOf(Box(4, 4, 20, 12))
    }

    @Test
    fun `manga-ocr reads the crop's own pixels, grey in every channel`() {
        val crop = Box(5, 2, 15, 8)
        val gray = IntArray(20 * 10) {
            if (it % 20 in crop.left until crop.right &&
                it / 20 in crop.top until crop.bottom
            ) {
                255
            } else {
                0
            }
        }

        MangaOcr.input(gray, 20, crop).toList() shouldContainOnly listOf(1f)
    }

    /**
     * Four columns to one, only the first of each four white, so a filter that averages them gives a quarter and one
     * that blends the two nearest gives none: each model is as good as it was trained to be only on its own filter.
     */
    @Test
    fun `each model's page is shrunk by the filter the model was trained with`() {
        val striped = { width: Int -> IntArray(width) { if (it % 4 == 0) 255 else 0 } }
        val page = { width: Int -> Raster(width, 1, striped(width).map { it * 0x010101 }.toIntArray()) }
        val crop = Box(0, 0, MangaOcr.SIZE * 4, 1)
        val quarter = 64 / 255f

        assertSoftly {
            BubbleDetector.input(page(BubbleDetector.SIDE * 4))[SECOND] shouldBe (quarter plusOrMinus 1e-5f)
            MangaOcr.input(striped(crop.width), crop.width, crop)[SECOND] shouldBe
                (quarter * 2 - 1 plusOrMinus 1e-5f)
            TextDetector.input(page(128), 32, 32)[SECOND] shouldBe ((0f - 0.485f) / 0.229f plusOrMinus 1e-5f)
        }
    }

    @Test
    fun `LaMa reads each colour plane in its order, 0 to 1`() {
        val planes = arrayOf(intArrayOf(255, 0), intArrayOf(51, 102), intArrayOf(0, 255))

        Lama.input(planes).toList() shouldBe listOf(1f, 0f, 0.2f, 0.4f, 0f, 1f)
    }

    @Test
    fun `manga-ocr's tokens become text without its marks or spaces, an ellipsis as dots`() {
        val vocab = listOf("[PAD]", "[UNK]", "[CLS]", "[SEP]", "[MASK]", "ダ", "メ", " ", "…")

        MangaOcr.text(vocab, listOf(2, 5, 7, 6, 8, 1)) shouldBe "ダメ..."
    }

    private companion object {
        // Clear of the edge, where a filter has fewer columns to read
        const val SECOND = 1
    }
}
