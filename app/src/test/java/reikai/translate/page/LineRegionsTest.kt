package reikai.translate.page

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.CsvSource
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

    @ParameterizedTest(name = "original {0}, English {1}")
    @CsvSource(delimiter = '|', value = ["一/快 | One/Hurry | One;Hurry", "一快 | One Hurry | ;"])
    fun `a box over a caption's line and a sound effect is split, a line of each language each, or none`(
        original: String,
        english: String,
        letterings: String,
    ) {
        // A caption's line at 300 px and a sound effect well below it, both inside one box
        val lines = listOf(Box(100, 300, 400, 315), Box(150, 400, 250, 440))
        // A slash in the case is a line break in the answer
        val region = region(Box(90, 290, 410, 450), original.replace('/', Char(10)), english.replace('/', Char(10)))

        LineRegions.joined(lines, listOf(region), W, H).map { it.lettering } shouldBe letterings.split(";")
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(
        delimiter = '|',
        value = [
            "overlapping columns, one repeating the other | 395, 420, 貴女 | 365, 405, 強い貴女 | 400, 370 | 1",
            "a column repeating its neighbour, side by side apart | 395, 420, 貴女 | 365, 388, 強い貴女 | 400, 370 | 1",
            "two columns touching, sharing no text | 395, 420, 貴女 | 365, 395, 強い | 400, 370 | 1",
            "two columns side by side, not touching | 395, 420, 貴女 | 365, 390, 強い | 400, 370 | 2",
            "a single character beside a column holding it | 395, 420, 女 | 365, 390, 強い貴女 | 400, 370 | 2",
            "overlapping boxes across the widest gap of three columns | 395, 420, 貴女 | 335, 397, 強い貴女 | 400, 380, 340 | 2",
        ],
    )
    fun `vertical columns read as overlapping or repeating regions become one`(
        case: String,
        first: String,
        second: String,
        columns: String,
        count: Int,
    ) {
        // Two columns 15 px wide and 100 px tall at the given lefts
        val lines = columns.split(",").map { it.trim().toInt() }.map { Box(it, 300, it + 15, 400) }
        val regions = listOf(first, second).map { spec ->
            val (left, right, original) = spec.split(",").map { it.trim() }
            region(Box(left.toInt(), 290, right.toInt(), 410), original, original)
        }

        LineRegions.joined(lines, regions, W, H).size shouldBe count
    }

    @ParameterizedTest(name = "the lower box top at {0}")
    @CsvSource("360", "339")
    fun `two bubbles stacked in one block stay apart, though their text shares kana`(top: Int) {
        // One column of text 20 px under another, the model's boxes apart or drifted a pixel into each other: within
        // the two glyphs that join a block
        val lines = listOf(Box(400, 300, 415, 335), Box(400, 355, 415, 395))
        val regions = listOf(
            region(Box(395, 290, 420, 340), "どうだった？", "How did it go?"),
            region(Box(395, top, 420, 410), "ダメだった。", "It didn't work out."),
        )

        LineRegions.joined(lines, regions, W, H) shouldBe regions
    }

    @ParameterizedTest(name = "lines {0} px apart: {1}")
    @CsvSource(delimiter = '|', value = ["25 | One/Two", "35 | One;Two"])
    fun `a block's one gap splits it only past two lines`(gap: Int, lettering: String) {
        // Two lines 15 px high in one block, one region over both with a line of each language each
        val lines = listOf(Box(100, 300, 400, 315), Box(100, 315 + gap, 400, 330 + gap))
        val region = region(Box(90, 290, 410, 340 + gap), "一\n二", "One\nTwo")

        LineRegions.joined(lines, listOf(region), W, H).map { it.lettering } shouldBe
            lettering.split(";").map { it.replace('/', '\n') }
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(
        delimiter = '|',
        value = [
            "columns, the box drifted below them | 400, 300, 415, 400; 370, 300, 385, 400 | 360, 290, 398, 520 | 1",
            "a caption's lines, the box a bubble's | 100, 300, 400, 315; 100, 320, 400, 335 | 90, 316, 410, 450 | 2",
        ],
    )
    fun `a box past its block joins over columns, not over a caption's lines`(
        case: String,
        lines: String,
        tall: String,
        count: Int,
    ) {
        fun box(spec: String) = spec.split(",").map { it.trim().toInt() }.let { (l, t, r, b) -> Box(l, t, r, b) }
        val of = lines.split(";").map(::box)
        val first = of.first()
        val regions = listOf(
            region(Box(first.left - 5, first.top - 5, first.right + 5, first.bottom + 3), "この本", "This book"),
            region(box(tall), "読んだことがある", "I've read"),
        )

        LineRegions.joined(of, regions, W, H).size shouldBe count
    }

    @Test
    fun `one column read in two touching pieces becomes one`() {
        val lines = listOf(Box(400, 300, 415, 400))
        val regions =
            listOf(
                region(Box(395, 290, 420, 340), "この本", "This book"),
                region(Box(395, 340, 420, 410), "読んだことがある", "I've read"),
            )

        LineRegions.joined(lines, regions, W, H).size shouldBe 1
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("apartCases")
    fun `lines that are not one caption stay apart`(case: String, lines: List<Box>, boxes: List<Box>) {
        // A different character each, so no region repeats another
        val regions = boxes.mapIndexed { i, b -> region(b, "一二三四"[i].toString(), "Word $i") }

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
                "one bubble's columns, evenly spaced wider than a line",
                listOf(Box(100, 300, 115, 400), Box(140, 300, 155, 400), Box(180, 300, 195, 400)),
                listOf(Box(90, 290, 205, 410)),
            ),
            Arguments.of(
                "a line beside a bubble-sized region",
                listOf(Box(100, 300, 400, 315), Box(100, 330, 380, 345)),
                listOf(Box(100, 300, 400, 315), Box(80, 280, 420, 400)),
            ),
        )
    }
}
