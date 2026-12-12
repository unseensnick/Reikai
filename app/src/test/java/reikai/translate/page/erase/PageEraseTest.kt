package reikai.translate.page.erase

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import reikai.translate.page.image.Box
import reikai.translate.page.image.Mask
import kotlin.math.hypot

/**
 * The erase's promise on drawn pages: lettering goes, and nothing the artist drew around it does. Its rules one by one,
 * the layers that keep an outline SAM's shape runs into among them, are checked against the spike's own erase on real
 * pages (`PageEraseParityTest`).
 */
class PageEraseTest {

    private val width = 400
    private val height = 400

    private fun mask(set: (x: Int, y: Int) -> Boolean) = BooleanArray(width * height) { set(it % width, it / width) }

    private fun shape(set: (x: Int, y: Int) -> Boolean) = Mask.page(width, height, mask(set))

    private fun count(test: (x: Int, y: Int) -> Boolean) = (0 until width * height).count {
        test(it % width, it / width)
    }

    // A bubble's outline round the page's centre, lettering in the middle of it
    private fun ring(x: Int, y: Int) = hypot(x - 200.0, y - 200.0) in 70.0..74.0

    // As SAM cuts a bubble: its paper, up to the outline
    private fun disk(x: Int, y: Int) = hypot(x - 200.0, y - 200.0) < 70.0

    private fun text(x: Int, y: Int) = x in 185 until 215 && y in 180 until 220 && (x / 4 + y / 4) % 2 == 0

    private val core = mask { x, y -> x in 185 until 215 && y in 180 until 220 }

    @Test
    fun `a bubble's lettering goes and its outline stays`() {
        val gray = IntArray(width * height) {
            if (ring(it % width, it / width) ||
                text(it % width, it / width)
            ) {
                20
            } else {
                245
            }
        }
        // SAM cuts the bubble, whatever it is asked; not a raw page, whose sweep would take the text without it
        val erase = PageErase(gray, core, width, height, raw = false) { _, _ -> shape(::disk) }

        val result = erase.run(listOf(EraseRegion(Box(462, 450, 538, 550), "こんにちは", "Hello")))

        val textLeft = count { x, y -> text(x, y) && !result.erase[y * width + x] }
        val outlineTaken = count { x, y -> ring(x, y) && result.erase[y * width + x] }
        result.letters.single().bubble shouldBe 1
        textLeft shouldBe 0
        outlineTaken shouldBe 0
    }

    @Test
    fun `a raw bubble boxed over only the foot of its column is still a bubble`() {
        // A tall bubble with a column down its left side; the model's box covers the column's lower third and runs on
        // below and to the right of it, and SAM's shape leaves the column out, as on a real page
        val bubble = { x: Int, y: Int -> hypot((x - 200) / 90.0, (y - 200) / 150.0) }
        val column = { x: Int, y: Int -> x in 150 until 170 && y in 120 until 290 }
        val core = mask { x, y -> column(x, y) }
        val gray = IntArray(width * height) {
            val x = it % width
            val y = it / width
            if (bubble(x, y) in 1.0..1.05 || (column(x, y) && (x / 4 + y / 4) % 2 == 0)) 20 else 245
        }
        val erase = PageErase(gray, core, width, height, raw = true) { _, _ ->
            shape { x, y -> bubble(x, y) < 1.0 && !(x < 185 && y in 105 until 305) }
        }

        val result = erase.run(listOf(EraseRegion(Box(375, 575, 575, 750), "くせーし！", "Damn it!")))

        val outlineTaken = count { x, y -> bubble(x, y) in 1.0..1.05 && result.erase[y * width + x] }
        result.letters.single().bubble shouldBe 1
        outlineTaken shouldBe 0
    }

    @ParameterizedTest(name = "under the last line: {0}")
    @CsvSource("paper, 0", "art, -1")
    fun `a bubble's last line SAM's shape left out is erased only on the bubble's paper`(under: String, left: Int) {
        // A long first line and a short second one in a round bubble; SAM's shape stops above the second line
        val first = { x: Int, y: Int -> x in 130 until 270 && y in 160 until 180 }
        val second = { x: Int, y: Int -> x in 150 until 200 && y in 200 until 210 }
        val strokes = { x: Int, y: Int ->
            (first(x, y) || second(x, y) || second(x - 3, y - 3) || second(x + 3, y + 3)) && (x / 4 + y / 4) % 2 == 0
        }
        val core = mask { x, y -> first(x, y) || second(x, y) }
        val gray = IntArray(width * height) {
            val x = it % width
            val y = it / width
            when {
                hypot(x - 200.0, y - 200.0) in 90.0..94.0 || strokes(x, y) -> 20
                under == "art" && y in 188 until 226 && hypot(x - 200.0, y - 200.0) < 90.0 -> 120
                else -> 245
            }
        }
        val erase = PageErase(gray, core, width, height, raw = false) { _, _ ->
            shape { x, y -> hypot(x - 200.0, y - 200.0) < 90.0 && y < 195 }
        }

        val result = erase.run(listOf(EraseRegion(Box(350, 400, 650, 550), "こんにちは", "Hello")))

        val secondLeft = count { x, y -> strokes(x, y) && y >= 195 && !result.erase[y * width + x] }
        (if (secondLeft == 0) 0 else -1) shouldBe left
    }

    @ParameterizedTest(name = "outline drawn: {0}")
    @CsvSource("true, 1", "false, 0")
    fun `a shape SAM cut short of half its text is a bubble only when an outline closes it`(
        drawn: Boolean,
        bubble: Int,
    ) {
        // Two lines of one size; SAM's shape stops between them, so the second line's text lies outside it
        val first = { x: Int, y: Int -> x in 130 until 270 && y in 160 until 180 }
        val second = { x: Int, y: Int -> x in 130 until 270 && y in 200 until 220 }
        val core = mask { x, y -> first(x, y) || second(x, y) }
        val gray = IntArray(width * height) {
            val x = it % width
            val y = it / width
            when {
                drawn && ring(x, y) -> 20
                (first(x, y) || second(x, y)) && (x / 4 + y / 4) % 2 == 0 -> 20
                else -> 245
            }
        }
        val erase =
            PageErase(gray, core, width, height, raw = false) { _, _ -> shape { x, y -> disk(x, y) && y < 190 } }

        val result = erase.run(listOf(EraseRegion(Box(325, 400, 675, 550), "こんにちは", "Hello")))

        result.letters.single().bubble shouldBe bubble
    }

    @Test
    fun `a caption on art goes and the panel border through its margin stays`() {
        // A grey textured panel with a caption at its centre and a border line running across just under it
        val gray = IntArray(width * height) {
            val x = it % width
            val y = it / width
            when {
                y in 231..233 -> 10
                text(x, y) -> 20
                else -> 150 + (x * 7 + y * 13) % 40
            }
        }
        val erase = PageErase(gray, core, width, height, raw = false) { _, _ -> Mask.empty(width, height) }

        val result = erase.run(listOf(EraseRegion(Box(425, 400, 575, 600), "看板", "Sign")))

        val textLeft = count { x, y -> text(x, y) && !result.erase[y * width + x] }
        val borderTaken = count { x, y -> y in 231..233 && result.erase[y * width + x] }
        result.letters.single().bubble shouldBe 0
        textLeft shouldBe 0
        borderTaken shouldBe 0
    }

    @ParameterizedTest(name = "{0} as {1}: erased {2}")
    @CsvSource("EXIT, Exit!, false", "Выход, Вход, true")
    fun `lettering already in the reader's language is left, whatever its script`(
        original: String,
        lettering: String,
        erased: Boolean,
    ) {
        val gray = IntArray(width * height) {
            if (ring(it % width, it / width) ||
                text(it % width, it / width)
            ) {
                20
            } else {
                245
            }
        }
        val erase = PageErase(gray, core, width, height, raw = false) { _, _ -> shape(::disk) }

        val result = erase.run(listOf(EraseRegion(Box(462, 450, 538, 550), original, lettering)))

        result.erase.any { it } shouldBe erased
    }

    @Test
    fun `a box of no size or off the page is passed over, not fatal to the page`() {
        val gray = IntArray(width * height) { if (text(it % width, it / width)) 20 else 245 }
        val erase = PageErase(gray, core, width, height, raw = false) { _, _ -> Mask.empty(width, height) }

        val result = erase.run(
            listOf(
                EraseRegion(Box(500, 500, 500, 600), "看板", "Sign"),
                EraseRegion(Box(1100, 0, 1200, 50), "看板", "Sign"),
            ),
        )

        result.letters shouldBe emptyList()
    }

    @Test
    fun `a region that rounds to no pixel on a page narrower than the reader's scale is left out`() {
        val gray = IntArray(width * height) {
            val x = it % width
            val y = it / width
            if (hypot(x - 200.0, y - 200.0) in 70.0..74.0 || (x in 185 until 215 && y in 180 until 220)) 20 else 245
        }
        val core = mask { x, y -> x in 185 until 215 && y in 180 until 220 }
        val erase = PageErase(gray, core, width, height, raw = false) { _, _ ->
            shape { x, y -> hypot(x - 200.0, y - 200.0) < 70.0 }
        }

        val erased = erase.run(listOf(EraseRegion(Box(500, 450, 501, 550), "こんにちは", "Hello")))

        erased.letters.size shouldBe 0
    }
}
