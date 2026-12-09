package reikai.translate.page

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import reikai.translate.page.image.Box

class LineRegionsTest {

    @Test
    fun `a caption read a line at a time, its boxes a line high, becomes one region over all its lines`() {
        // Three lines 15 px high; the model's boxes each sit a line above their text, the last line under none
        val lines = listOf(Box(100, 300, 400, 315), Box(100, 330, 380, 345), Box(100, 360, 300, 375))
        val regions = listOf(
            region(Box(100, 270, 400, 300), "一", "One"),
            region(Box(100, 300, 400, 330), "二", "two"),
            region(Box(100, 330, 400, 360), "三", "three"),
        )

        val joined = LineRegions.joined(lines, regions, W, H).single()

        joined.original shouldBe "一 二 三"
        joined.lettering shouldBe "One two three"
        joined.box shouldBe Box(100, 270, 400, 375).onPage(W, H)
    }

    @Test
    fun `a region of a caption's first two lines and one of its third become one`() {
        val lines = listOf(Box(100, 300, 400, 315), Box(100, 330, 380, 345), Box(100, 360, 300, 375))
        val regions = listOf(
            region(Box(100, 285, 400, 352), "一二", "One two"),
            region(Box(100, 366, 400, 396), "三", "three"),
        )

        LineRegions.joined(lines, regions, W, H).single().lettering shouldBe "One two three"
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("apartCases")
    fun `lines that are not one caption stay apart`(case: String, lines: List<Box>, boxes: List<Box>) {
        val regions = boxes.mapIndexed { i, b -> region(b, "字$i", "Word $i") }

        LineRegions.joined(lines, regions, W, H) shouldBe regions
    }

    companion object {
        private const val W = 1000
        private const val H = 1500

        private fun region(box: Box, original: String, lettering: String) =
            PageRegion(box.onPage(W, H), original, lettering, letterBox = null)

        @JvmStatic
        fun apartCases() = listOf(
            Arguments.of(
                "a name over an age, two sizes",
                listOf(Box(100, 300, 400, 330), Box(100, 345, 200, 357)),
                listOf(Box(100, 300, 400, 330), Box(100, 345, 200, 357)),
            ),
            Arguments.of(
                "vertical columns",
                listOf(Box(400, 300, 415, 340), Box(370, 300, 385, 340)),
                listOf(Box(400, 300, 415, 340), Box(370, 300, 385, 340)),
            ),
            Arguments.of(
                "a line beside a bubble-sized region",
                listOf(Box(100, 300, 400, 315), Box(100, 330, 380, 345)),
                listOf(Box(100, 300, 400, 315), Box(80, 280, 420, 400)),
            ),
        )
    }
}
