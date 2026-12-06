package reikai.translate.page

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import reikai.novel.translate.engine.BoxStyle
import reikai.novel.translate.engine.ReadsImages
import reikai.novel.translate.engine.TranslationFailure
import reikai.novel.translate.engine.TranslationResult.ErrorCode

class PageReaderTest {

    /** Answers each question in turn; a null answer is a request that failed. */
    private class Engine(override val boxes: BoxStyle, vararg answers: String?) : ReadsImages {
        private val left = ArrayDeque(answers.toList())

        override suspend fun askAboutImage(jpeg: ByteArray, prompt: String): String =
            left.removeFirst() ?: throw TranslationFailure("HTTP 429", ErrorCode.RATE_LIMITED)
    }

    /** A 720 x 1500 page; a part is encoded at the long side asked for. */
    private object Page : PageImage {
        override val width = 720
        override val height = 1500

        override fun whole(maxSide: Int, maxPixels: Int) = EncodedImage(ByteArray(0), width, height)

        override fun part(left: Int, top: Int, right: Int, bottom: Int, longSide: Int): EncodedImage {
            val scale = longSide.toFloat() / maxOf(right - left, bottom - top)
            return EncodedImage(ByteArray(0), ((right - left) * scale).toInt(), ((bottom - top) * scale).toInt())
        }
    }

    private suspend fun read(engine: Engine, mode: PageMode = PageMode.OVERLAID) =
        PageReader(engine).read(Page, mode, "Spanish")

    @ParameterizedTest
    @EnumSource(BoxStyle::class)
    fun `a box in any engine's convention lands on the same part of the page`(style: BoxStyle) = runTest {
        // a quarter to half across, a tenth to a fifth down, in each convention
        val box = when (style) {
            BoxStyle.PIXELS -> "\"box\": [180, 150, 360, 300]"
            BoxStyle.YX_1000 -> "\"box_2d\": [100, 250, 200, 500]"
            BoxStyle.XY_1000 -> "\"box\": [250, 100, 500, 200]"
        }

        val regions = read(Engine(style, """{"regions": [{$box, "text": "x", "english": ""}]}"""))

        regions.single().box shouldBe PageBox(0.25f, 0.1f, 0.5f, 0.2f)
    }

    @Test
    fun `the close-up's box is mapped back onto the page, and the first read's English is kept`() = runTest {
        val engine = Engine(
            BoxStyle.XY_1000,
            """{"regions": [{"box": [250, 100, 500, 200], "text": "x", "english": "HELLO"}]}""",
            // the whole crop, and a misreading of the English
            """{"english": "HALLO", "box": [0, 0, 1000, 1000]}""",
        )

        val region = read(engine).single()

        // the crop reaches 0.6 of the box's width plus 20 px sideways and a quarter of its height plus 20 px
        region.letterBox shouldBe PageBox(52f / 720, 92f / 1500, 488f / 720, 357f / 1500)
        region.lettering shouldBe "HELLO"
    }

    @Test
    fun `a raw page's regions are lettered with their translation`() = runTest {
        val engine = Engine(
            BoxStyle.XY_1000,
            """{"regions": [{"box": [250, 100, 500, 200], "text": "x", "translation": "Hola"}]}""",
            """{"box": [0, 0, 1000, 1000]}""",
        )

        read(engine, PageMode.RAW).single().lettering shouldBe "Hola"
    }

    @Test
    fun `a close-up request that fails fails the page rather than dropping every region's box`() = runTest {
        val engine = Engine(
            BoxStyle.XY_1000,
            """{"regions": [{"box": [250, 100, 500, 200], "text": "x", "english": "HELLO"}]}""",
            null,
        )

        shouldThrow<TranslationFailure> { read(engine) }
    }

    @Test
    fun `a close-up that cannot be read keeps the region on the first read's box alone`() = runTest {
        val engine = Engine(
            BoxStyle.XY_1000,
            """{"regions": [{"box": [250, 100, 500, 200], "text": "x", "english": "HELLO"}]}""",
            "Sorry, I can't see any text.",
        )

        val region = read(engine).single()

        region.box shouldBe PageBox(0.25f, 0.1f, 0.5f, 0.2f)
        region.letterBox shouldBe null
    }
}
