package reikai.translate.page.letter

import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import reikai.translate.page.erase.Letter
import reikai.translate.page.image.Box
import kotlin.math.hypot

/**
 * The lettering's rules that the recorded pages never reach, on drawn pages with a plain measure (half the size per
 * character). The rest are checked against the spike's own lettering (`LetteringParityTest`).
 */
class LetteringTest {

    private val size = 400
    private val lettering = Lettering { text, px -> text.length * px * 0.5 }

    @Test
    fun `a bubble's lettering shrinks off a caption that crosses into the bubble`() {
        val labels = IntArray(size * size) { if (hypot(it % size - 200.0, it / size - 200.0) < 120) 1 else 0 }
        val bubble =
            Letter("Where did everyone go so suddenly tonight", Box(170, 150, 230, 250), 200.0, 200.0, 1, 0, 30.0)
        val caption = Letter("Later", Box(120, 236, 280, 260), 200.0, 248.0, 0, 0, 20.0)

        val lines = lettering.lay(
            listOf(bubble, caption),
            labels,
            BooleanArray(size * size),
            IntArray(size * size) {
                255
            },
            size,
            size,
        ).filter { !it.outlined }

        lines.shouldNotBeEmpty()
        lines.count { it.top + it.size * 1.12 > caption.textBox.top - 6 } shouldBe 0
    }

    @Test
    fun `a caption's lines stay within a tenth of its box above and below`() {
        val caption = Letter("one two three four five six", Box(100, 100, 300, 140), 200.0, 120.0, 0, 0, 40.0)

        val lines = lettering.lay(
            listOf(caption),
            IntArray(size * size),
            BooleanArray(size * size),
            IntArray(size * size) {
                255
            },
            size,
            size,
        )

        lines.shouldNotBeEmpty()
        lines.count { it.top < 96.0 || it.top + it.size * 1.12 > 144.0 } shouldBe 0
    }

    @Test
    fun `a blank answer is not lettered and leaves the plate beside it its own size`() {
        val left = Letter("", Box(60, 100, 180, 130), 120.0, 115.0, 0, 0, 30.0)
        val right = Letter("Kazu", Box(220, 100, 340, 130), 280.0, 115.0, 0, 0, 30.0)

        val lines = lettering.lay(
            listOf(left, right),
            IntArray(size * size),
            BooleanArray(size * size),
            IntArray(size * size) {
                255
            },
            size,
            size,
        )

        lines.map { it.text to it.size } shouldBe listOf("Kazu" to 24)
    }

    @Test
    fun `two balloons at one height far apart keep their own sizes`() {
        // Boxes of one size at one height: a small balloon at the left, a big one at the right
        val labels = IntArray(size * size) {
            val x = it % size
            val y = it / size
            when {
                hypot(x - 60.0, y - 200.0) < 30 -> 1
                hypot(x - 300.0, y - 200.0) < 80 -> 2
                else -> 0
            }
        }
        val small = Letter("Where did everyone go", Box(40, 185, 80, 215), 60.0, 200.0, 1, 0, 30.0)
        val big = Letter("Hi", Box(280, 185, 320, 215), 300.0, 200.0, 2, 0, 30.0)

        val lines = lettering.lay(
            listOf(small, big),
            labels,
            BooleanArray(size * size),
            IntArray(size * size) {
                255
            },
            size,
            size,
        )

        lines.last().size shouldBe 44
    }

    @Test
    fun `english too long for its bubble at any size is set at the smallest size, centred on the bubble`() {
        val labels = IntArray(size * size) { if (hypot(it % size - 200.0, it / size - 200.0) < 20) 1 else 0 }
        // Either word alone is wider than the bubble, so the two stack, each let out only as far as it needs
        val tiny = Letter("Hippopotamus Rhinoceros", Box(190, 190, 210, 210), 200.0, 200.0, 1, 0, 10.0)

        val lines = lettering.lay(
            listOf(tiny),
            labels,
            BooleanArray(size * size),
            IntArray(size * size) {
                255
            },
            size,
            size,
        )

        lines.map { Triple(it.text, it.size, it.mid) } shouldBe
            listOf(Triple("Hippopotamus", 8, 200.0), Triple("Rhinoceros", 8, 200.0))
    }

    @Test
    fun `a bubble cut to its text's own column letters on the open paper around it`() {
        // A white panel between two walls of ink, the bubble's shape only the original's narrow column
        val labels = IntArray(size * size) { if (it % size in 190 until 215 && it / size in 150 until 260) 1 else 0 }
        val gray = IntArray(size * size) { if (it % size < 120 || it % size >= 290) 20 else 245 }
        val column = Letter("Crybaby!", Box(192, 155, 213, 255), 202.0, 205.0, 1, 0, 27.0)

        val line = lettering.lay(listOf(column), labels, BooleanArray(size * size), gray, size, size).single()

        val half = line.text.length * line.size * 0.25
        (line.size >= 30) shouldBe true
        (line.mid - half >= 120 && line.mid + half <= 290) shouldBe true
    }

    @ParameterizedTest(name = "spans {0}: axis {1}")
    @CsvSource(
        // Held by the most lines before reaching furthest: the wide line's own middle is held by it alone
        "0-10;0-10;0-1000, 5.0",
        // Of the middles every line holds, the one they reach furthest from
        "0-60;0-100;0-100, 50.0",
        // Two middles with equal room: the first from the top
        "0-20;1-21, 10.0",
    )
    fun `the axis is the middle the most lines hold, then the one with most room`(spans: String, axis: Double) {
        val parsed = spans.split(';').map { span -> span.split('-').let { it[0].toDouble() to it[1].toDouble() } }

        axisOf(parsed) shouldBe axis
    }

    @Test
    fun `a line holds an axis only strictly inside it`() {
        reach(0.0 to 10.0, 10.0) shouldBe null
        reach(0.0 to 10.0, 4.0) shouldBe (0.0 to 8.0)
    }

    @ParameterizedTest(name = "the hole is a drawing the erase kept: {0}")
    @CsvSource("true", "false")
    fun `a bubble's lines go round a drawing the erase kept in it, and across any other hole`(drawing: Boolean) {
        // A square bubble with a figure in its middle, which its label leaves out
        val figure = { x: Int, y: Int -> x in 175 until 225 && y in 175 until 225 }
        val labels = IntArray(size * size) {
            val x = it % size
            val y = it / size
            if (x in 100 until 300 && y in 100 until 300 && !figure(x, y)) 1 else 0
        }
        val drawings = BooleanArray(size * size) { drawing && figure(it % size, it / size) }
        val bubble = Letter("A few words here and there", Box(150, 150, 250, 250), 200.0, 200.0, 1, 0, 20.0)

        val lines = lettering.lay(listOf(bubble), labels, drawings, IntArray(size * size) { 255 }, size, size)

        val over = lines.count { line ->
            val half = line.text.length * line.size * 0.5 / 2
            line.mid - half < 225 && line.mid + half > 175 && line.top < 225 && line.top + line.size > 175
        }
        lines.shouldNotBeEmpty()
        (over == 0) shouldBe drawing
    }

    @Test
    fun `a notched box's lines all centre on one axis, beside the notch`() {
        // A corner cut out at the top right, as a panel's corner notches a box
        val labels = IntArray(size * size) {
            val x = it % size
            val y = it / size
            if (x in 100 until 300 && y in 100 until 300 && !(x >= 220 && y < 170)) 1 else 0
        }
        val bubble = Letter(
            "While seriously considering whether tomatoes are fruits or not I suddenly remember you",
            Box(120, 120, 280, 280),
            200.0,
            200.0,
            1,
            0,
            20.0,
        )

        val lines = lettering.lay(
            listOf(bubble),
            labels,
            BooleanArray(size * size),
            IntArray(size * size) {
                255
            },
            size,
            size,
        )

        lines.shouldNotBeEmpty()
        lines.map { it.mid }.distinct() shouldBe listOf(159.5)
    }

    @ParameterizedTest(name = "on grey {0}: light {1}")
    @CsvSource("0, true", "109, true", "110, false", "255, false")
    fun `lettering on a dark ground is light`(ground: Int, light: Boolean) {
        val caption = Letter("It was a dark night", Box(100, 180, 300, 220), 200.0, 200.0, 0, 0, 20.0)

        val lines = lettering.lay(
            listOf(caption),
            IntArray(size * size),
            BooleanArray(size * size),
            IntArray(size * size) {
                ground
            },
            size,
            size,
        )

        lines.shouldNotBeEmpty()
        lines.map { it.light }.distinct() shouldBe listOf(light)
    }

    @Test
    fun `a caption that fits its box small beside its original stays in its box`() {
        // Under 0.6 of its original's glyph size, where a bubble would look for more paper
        val caption = Letter("Wee-woo", Box(180, 190, 220, 210), 200.0, 200.0, 0, 0, 60.0)

        val lines = lettering.lay(
            listOf(caption),
            IntArray(size * size),
            BooleanArray(size * size),
            IntArray(size * size) {
                255
            },
            size,
            size,
        )

        lines.shouldNotBeEmpty()
        lines.count { it.mid + it.text.length * it.size * 0.25 > 221 || it.top < 188 } shouldBe 0
    }

    @ParameterizedTest(
        name = "bubble from x {0} above y {1}, other text from x {2}: size {3}, within x {4} and below y {5}",
    )
    @CsvSource(
        // Open art: out to the box grown by its longer side
        "400, 250, 380, 16, 260, 150",
        // Stops before a bubble's paper
        "225, 250, 380, 16, 225, 150",
        // Stops before another region's text and its margin
        "400, 250, 230, 16, 224, 150",
        // Centred on the rows left below a bubble across the box's top
        "0, 185, 380, 16, 260, 185",
    )
    fun `a caption that fits its box at no size letters larger on the art around it`(
        bubbleLeft: Int,
        bubbleBottom: Int,
        otherLeft: Int,
        expected: Int,
        right: Double,
        top: Double,
    ) {
        val labels = IntArray(size * size) {
            if (it % size >= bubbleLeft && it / size in 150 until bubbleBottom) 1 else 0
        }
        val caption = Letter("Wee-woo wee-woo wee-woo", Box(180, 190, 220, 210), 200.0, 200.0, 0, 0, 20.0)
        val other = Letter("Hi", Box(otherLeft, 195, otherLeft + 20, 205), otherLeft + 10.0, 200.0, 0, 0, 10.0)

        val lines = lettering.lay(
            listOf(caption, other),
            labels,
            BooleanArray(size * size),
            IntArray(size * size) {
                255
            },
            size,
            size,
        )
            .filter { it.text != "Hi" }

        lines.map { it.size }.distinct() shouldBe listOf(expected)
        lines.count { it.mid + it.text.length * it.size * 0.25 > right } shouldBe 0
        lines.count { it.top < top } shouldBe 0
    }
}
