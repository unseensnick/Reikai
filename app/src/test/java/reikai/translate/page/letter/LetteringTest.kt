package reikai.translate.page.letter

import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.doubles.plusOrMinus
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.ints.shouldBeGreaterThanOrEqual
import io.kotest.matchers.ints.shouldBeLessThanOrEqual
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import reikai.translate.page.erase.Letter
import reikai.translate.page.image.Box
import kotlin.math.abs
import kotlin.math.hypot

/**
 * The lettering's rules that the recorded pages never reach, on drawn pages with a plain measure (half the size per
 * character). The rest are checked against the spike's own lettering (`LetteringParityTest`).
 */
class LetteringTest {

    private val size = 400
    private val lettering = Lettering({ text, px -> text.length * px * 0.5 })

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

    /** Its original is already erased, so English left out here would leave a blank bubble on a page kept as whole. */
    @ParameterizedTest(name = "a shape {0} px high")
    @CsvSource("0", "3", "200")
    fun `a bubble's English is lettered even where its shape leaves no room for it`(high: Int) {
        val labels = IntArray(size * size) {
            if (it / size in 200 until 200 + high &&
                it % size in 100 until 300
            ) {
                1
            } else {
                0
            }
        }
        val letter = Letter("Hello there", Box(150, 190, 250, 210), 200.0, 200.0, 1, 0, 20.0)

        val lines = lettering.lay(
            listOf(letter),
            labels,
            BooleanArray(size * size),
            IntArray(size * size) { 255 },
            size,
            size,
        )

        lines.joinToString(" ") { it.text } shouldBe "Hello there"
    }

    // A page 400 square; the box is the original's, against an edge of it
    @ParameterizedTest(name = "{0}, bubble {1}")
    @CsvSource(
        "a tall column at the left, 0, 2, 100, 22, 300, Everyone run away from here right now",
        "a tall column at the right, 0, 378, 100, 398, 300, Everyone run away from here right now",
        "a long word at the left, 0, 2, 100, 22, 120, Uncharacteristically",
        "a long word at the bottom, 0, 100, 385, 140, 399, Uncharacteristically unbelievable nonsense everywhere",
        "a bubble with no room, 1, 2, 100, 22, 300, Everyone run away from here right now",
        "a long word at the top of one, 1, 100, 1, 140, 11, Uncharacteristically unbelievable nonsense everywhere",
    )
    fun `lettering on its original's own box stays on the page`(
        case: String,
        bubble: Int,
        left: Int,
        top: Int,
        right: Int,
        bottom: Int,
        english: String,
    ) {
        val box = Box(left, top, right, bottom)
        val letter = Letter(english, box, (left + right) / 2.0, (top + bottom) / 2.0, bubble, 0, 20.0)

        val lines = lay(listOf(letter))

        lines.joinToString(" ") { it.text } shouldBe english
        lines.filter {
            val half = it.text.length * it.size * 0.25
            it.mid - half < 0 || it.mid + half > size || it.top < 0 || it.top + it.size * Lettering.LINE_HEIGHT > size
        } shouldBe emptyList()
    }

    /** Both in one bubble whose shape leaves neither room, so each is lettered on its own box. */
    @Test
    fun `a bubble's line lettered on its own box shrinks off its neighbour in the bubble`() {
        val line = Letter("Hello there", Box(100, 180, 200, 220), 150.0, 200.0, 1, 0, 30.0)
        val beside = Letter("Hi", Box(202, 180, 222, 220), 212.0, 200.0, 1, 0, 20.0)

        val lines = lay(listOf(line, beside)).filter { it.text != "Hi" }

        lines.joinToString(" ") { it.text } shouldBe "Hello there"
        lines.filter { it.mid + it.text.length * it.size * 0.25 > 202 - Lettering.HIT_MARGIN } shouldBe emptyList()
    }

    /** Their columns stand too close for either to clear the other at any size, so shrinking would gain nothing. */
    @Test
    fun `a line that meets its neighbour at every size keeps its own`() {
        val line = Letter("Everyone run away from here right now", Box(100, 100, 130, 300), 115.0, 200.0, 1, 0, 30.0)
        val beside = Letter("Uncle is coming back tonight", Box(134, 100, 164, 300), 149.0, 200.0, 1, 0, 30.0)

        val together = lay(listOf(line, beside)).filter { it.mid == 115.0 }

        together.map { it.text to it.size } shouldBe lay(listOf(line)).map { it.text to it.size }
    }

    // On a page with no bubble's shape on it
    private fun lay(letters: List<Letter>) =
        lettering.lay(
            letters,
            IntArray(size * size),
            BooleanArray(size * size),
            IntArray(size * size) {
                255
            },
            size,
            size,
        )

    // Two parts of one caption on the art laid onto each other, one upright and one lying: lettered as one, in the
    // reading order every stage takes (Box.inReadingOrder): columns right to left as half of them stand upright, so
    // the lying part, further right, goes first though it starts lower
    @Test
    fun `a caption's upright and lying parts laid onto each other are lettered as one, in reading order`() {
        val upright = Letter("first", Box(100, 100, 140, 300), 120.0, 200.0, 0, 0, 20.0)
        val lying = Letter("second", Box(105, 180, 200, 220), 152.0, 200.0, 0, 0, 20.0)

        val lines = lettering.lay(
            listOf(upright, lying),
            IntArray(size * size),
            BooleanArray(size * size),
            IntArray(size * size) { 255 },
            size,
            size,
        )

        lines.joinToString(" ") { it.text } shouldBe "second first"
    }

    /** A caption font twice as wide fits a caption smaller, and only a caption: speech keeps the lettering font. */
    @ParameterizedTest(name = "caption {0}")
    @CsvSource("true", "false")
    fun `a caption is fitted and drawn in the caption font, other text in the lettering font`(caption: Boolean) {
        val wideCaptions = Lettering({ text, px -> text.length * px * 0.5 }, { text, px -> text.length * px * 1.0 })
        val letter =
            Letter("one two three four five six", Box(100, 100, 300, 140), 200.0, 120.0, 0, 0, 20.0, caption = caption)
        fun sizes(by: Lettering) = by.lay(
            listOf(letter),
            IntArray(size * size),
            BooleanArray(size * size),
            IntArray(size * size) { 255 },
            size,
            size,
        )

        val lines = sizes(wideCaptions)

        (lines.map { it.size } != sizes(lettering).map { it.size }) shouldBe caption
        lines.map { it.caption }.distinct() shouldBe listOf(caption)
    }

    /**
     * Two regions on the art, the lower with its box at [lowerTop] and glyph [lowerGlyph]: a caption's two lines the read
     * gave apart land on each other and are lettered as one, the upper first. Far apart, or of another size, they are
     * lettered apart. Regions in bubbles are never joined, which the lettering parity pages pin.
     */
    @ParameterizedTest(name = "{0}")
    @CsvSource(
        delimiter = '|',
        textBlock = """
        a caption's lines, boxes overlapping  | 106 | 14 | true
        a caption's lines, far apart          | 260 | 14 | false
        another size, boxes overlapping       | 106 | 30 | false""",
    )
    fun `two regions on the art lettered onto each other are lettered as one, the upper first`(
        case: String,
        lowerTop: Int,
        lowerGlyph: Double,
        joined: Boolean,
    ) {
        val upper = Letter("Three people unseen", Box(100, 100, 300, 114), 200.0, 107.0, 0, 0, 14.0)
        val lower = Letter(
            "drawn along by the song",
            Box(100, lowerTop, 300, lowerTop + 14),
            200.0,
            lowerTop + 7.0,
            0,
            0,
            lowerGlyph,
        )

        val lines = lettering.lay(
            listOf(lower, upper),
            IntArray(size * size),
            BooleanArray(size * size),
            IntArray(size * size) { 255 },
            size,
            size,
        )

        // One block's lines share its size, each a line's height under the one before; two blocks break that
        val byTop = lines.sortedBy { it.top }
        val oneBlock = byTop.zipWithNext().all { (a, b) ->
            a.size == b.size && abs(b.top - a.top - a.size * 1.12) < 0.5
        }
        oneBlock shouldBe joined
        if (joined) {
            lines.sortedBy { it.top }.joinToString(" ") { it.text } shouldBe
                "Three people unseen drawn along by the song"
        }
    }

    /**
     * A vertical caption's two columns the read gave apart, side by side on the art: read right to left, the right one
     * first though it starts lower (Japanese indents a first column), so its English leads the block.
     */
    @Test
    fun `a vertical caption's columns lettered onto each other are joined right to left`() {
        val right = Letter("Far away in the hills", Box(200, 120, 230, 320), 215.0, 220.0, 0, 0, 30.0)
        val left = Letter("an old man lived alone", Box(176, 100, 206, 300), 191.0, 200.0, 0, 0, 30.0)

        val lines = lettering.lay(
            listOf(left, right),
            IntArray(size * size),
            BooleanArray(size * size),
            IntArray(size * size) { 255 },
            size,
            size,
        )

        lines.sortedBy { it.top }.joinToString(" ") { it.text } shouldBe "Far away in the hills an old man lived alone"
    }

    @Test
    fun `a caption's lines stay within a tenth of its box above and below`() {
        val caption = Letter("one two three four five six", Box(100, 100, 300, 140), 200.0, 120.0, 0, 0, 20.0)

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

    @ParameterizedTest(name = "{0}")
    @CsvSource(
        delimiter = '|',
        textBlock = """
        a bubble narrow at its middle, wide above | true
        a square bubble                           | false""",
    )
    fun `a bubble's lines go where they letter largest when its middle letters small, else stay centred`(
        case: String,
        narrowMiddle: Boolean,
    ) {
        // A wide band at 100..190 over a stem 40 wide at 180..220, or a plain square at 100..300
        val labels = IntArray(size * size) {
            val x = it % size
            val y = it / size
            val inside = if (narrowMiddle) {
                (x in 100 until 300 && y in 100 until 190) || (x in 180 until 220 && y in 190 until 300)
            } else {
                x in 100 until 300 && y in 100 until 300
            }
            if (inside) 1 else 0
        }
        val bubble = Letter("A few words here and there for you", Box(110, 110, 290, 290), 200.0, 200.0, 1, 0, 20.0)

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

        val middle = (lines.first().top + lines.last().top + lines.last().size * 1.12) / 2
        lines.shouldNotBeEmpty()
        (lines.last().top + lines.last().size < 190) shouldBe narrowMiddle
        (abs(middle - 200) < 3) shouldBe !narrowMiddle
    }

    @Test
    fun `a bubble's lines never open on a lone word over a far wider line`() {
        // A cap a line high and 70 wide over a wide body: centred on the middle, the first line would sit in the cap
        val labels = IntArray(size * size) {
            val x = it % size
            val y = it / size
            if ((x in 165 until 235 && y in 178 until 200) || (x in 80 until 320 && y in 200 until 364)) 1 else 0
        }
        val bubble = Letter(
            "So the long and winding road that leads to your door will never disappear, I have seen that road before",
            Box(90, 180, 310, 350),
            200.0,
            240.0,
            1,
            0,
            8.0,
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

        lines.size shouldBeGreaterThan 2
        (lines[0].text.split(" ").size == 1 && lines[1].text.split(" ").size >= 3) shouldBe false
    }

    @Test
    fun `beside a drawing a bubble's rows keep to the original text's side, not the wider one`() {
        // A figure right of the middle leaves the wider run on the left; the original text was on the right
        val figure = { x: Int, y: Int -> x in 200 until 250 && y in 160 until 240 }
        val labels = IntArray(size * size) {
            val x = it % size
            val y = it / size
            if (x in 100 until 300 && y in 100 until 300 && !figure(x, y)) 1 else 0
        }
        val drawings = BooleanArray(size * size) { figure(it % size, it / size) }
        val bubble = Letter("Words beside it", Box(255, 170, 295, 230), 275.0, 200.0, 1, 0, 6.0)

        val lines = lettering.lay(listOf(bubble), labels, drawings, IntArray(size * size) { 255 }, size, size)

        val acrossFigure = lines.filter { it.top < 240 && it.top + it.size > 160 }
        acrossFigure.shouldNotBeEmpty()
        acrossFigure.all { it.mid > 250 } shouldBe true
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
    fun `a name plate's line keeps to its plate, never the open paper round it`() {
        // A plate at 100..220 on white paper, its middle row split out as a line of its own
        val labels = IntArray(size * size) {
            val x = it % size
            val y = it / size
            if (x in 100 until 220 && y in 100 until 200) 1 else 0
        }
        val row = Letter("son of the chicken shop,", Box(110, 140, 210, 160), 160.0, 150.0, 1, 0, 60.0, ownSize = true)

        val lines = lettering.lay(
            listOf(row),
            labels,
            BooleanArray(size * size),
            IntArray(size * size) {
                255
            },
            size,
            size,
        )

        lines.shouldNotBeEmpty()
        lines.count {
            it.mid - it.text.length * it.size * 0.25 < 100 || it.mid + it.text.length * it.size * 0.25 > 220
        } shouldBe
            0
    }

    @ParameterizedTest(name = "original glyph {0}: within x {1}..{2}, size {3}..{4}")
    @CsvSource(
        // Under 0.6 of its original's glyph in its box: takes the art round it, up to half the original's height
        "60, 140, 260, 20, 30",
        // Near its original's size in its box: stays in it
        "16, 179, 221, 1, 16",
    )
    fun `a caption lettered small in its box takes the art round it, up to half its original's size`(
        glyph: Double,
        left: Int,
        right: Int,
        least: Int,
        most: Int,
    ) {
        val caption = Letter("Wee-woo", Box(180, 190, 220, 210), 200.0, 200.0, 0, 0, glyph)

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
        lines.count {
            it.mid - it.text.length * it.size * 0.25 < left ||
                it.mid + it.text.length * it.size * 0.25 > right
        } shouldBe
            0
        lines.maxOf { it.size } shouldBeLessThanOrEqual most
        lines.minOf { it.size } shouldBeGreaterThanOrEqual least
    }

    // A sound effect lettered small in its box, widened onto the art for size, with other text above it: the free rows'
    // middle sits 20 px below its own, and it moves back toward its own as far as its line fits under the other text
    @Test
    fun `a caption widened for size stays as near its own middle as its lines fit`() {
        val caption = Letter("Wee-woo", Box(180, 190, 220, 210), 200.0, 200.0, 0, 0, 60.0)
        val above = Letter("Hi", Box(180, 150, 220, 185), 200.0, 167.5, 0, 0, 10.0)

        val line = lettering.lay(
            listOf(caption, above),
            IntArray(size * size),
            BooleanArray(size * size),
            IntArray(size * size) { 255 },
            size,
            size,
        ).single { it.text == "Wee-woo" }

        (line.top + line.size * Lettering.LINE_HEIGHT / 2) shouldBe (208.0 plusOrMinus 0.01)
    }

    // A sound effect lettered small in its tall box, widened onto open art for size: no wider than its box and a
    // glyph each side, so it takes two lines, and those break between its two sentences
    @Test
    fun `a sound effect widened for size keeps to its box's width and breaks at its sentences`() {
        val caption = Letter("Hurry! Run now!", Box(180, 150, 220, 250), 200.0, 200.0, 0, 0, 50.0)

        val lines = lettering.lay(
            listOf(caption),
            IntArray(size * size),
            BooleanArray(size * size),
            IntArray(size * size) { 255 },
            size,
            size,
        )

        lines.map { it.text } shouldBe listOf("Hurry!", "Run now!")
        lines.count {
            it.mid - it.text.length * it.size * 0.25 < 130 || it.mid + it.text.length * it.size * 0.25 > 270
        } shouldBe
            0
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

    @ParameterizedTest(name = "{0}")
    @CsvSource(
        delimiter = '|',
        textBlock = """
        english that fits                                   | Hi                      | 80 | 30 | 5   | false |
        english that fits at no size                        | Hippo rhino hippo rhino hippo | 20 | 30 | 5   | false | 5
        three words or fewer, small for its box             | Hippopotamus Rhinoceros | 20 | 30 | 5   | false |
        as small as its original: no room to grow | Hippo rhino hippo rhino hippo | 20 | 10 | 5   | false |
        small for its original, still readable | Where did everyone go so suddenly tonight | 90 | 60 | 5 | false |
        one bubble's columns joined from two regions        | Hippo rhino hippo rhino hippo | 20 | 30 | 1;2 | false |
        a name plate's line, split from its region | Hippo rhino hippo rhino hippo | 20 | 30 | 5   | true  |""",
    )
    fun `a region whose own english letters under the floor is reported cramped`(
        case: String,
        text: String,
        radius: Double,
        glyph: Double,
        from: String,
        ownSize: Boolean,
        cramped: String?,
    ) {
        val labels = IntArray(size * size) { if (hypot(it % size - 200.0, it / size - 200.0) < radius) 1 else 0 }
        val letter = Letter(
            text,
            Box(190, 190, 210, 210),
            200.0,
            200.0,
            1,
            0,
            glyph,
            ownSize = ownSize,
            from = from.split(';').map(String::toInt),
        )

        val laid = lettering.laid(
            listOf(letter),
            labels,
            BooleanArray(size * size),
            IntArray(size * size) { if (labels[it] == 0) 20 else 255 },
            size,
            size,
        )

        laid.cramped shouldBe listOfNotNull(cramped?.toInt())
    }

    @Test
    fun `a bubble small only for sharing an alike neighbour's size is left to that neighbour`() {
        val labels = IntArray(size * size) {
            val x = it % size
            val y = it / size
            when {
                hypot(x - 150.0, y - 200.0) < 45 -> 1
                hypot(x - 250.0, y - 200.0) < 45 -> 2
                else -> 0
            }
        }
        val long = "Where did everyone go so suddenly tonight, and why did nobody tell me a single thing before " +
            "they all left the village and the hall and the old road behind them without a word or a letter, " +
            "not even a note on the door of the inn where we had all agreed to meet when the bell rang at dusk"
        val crammed = Letter(long, Box(110, 185, 190, 215), 150.0, 200.0, 1, 0, 30.0, from = listOf(0))
        val short = Letter("Hi", Box(210, 185, 290, 215), 250.0, 200.0, 2, 0, 30.0, from = listOf(1))

        val laid = lettering.laid(
            listOf(crammed, short),
            labels,
            BooleanArray(size * size),
            IntArray(size * size) { if (labels[it] == 0) 20 else 255 },
            size,
            size,
        )

        laid.lines.last().size shouldBeLessThanOrEqual 10
        laid.cramped shouldBe listOf(0)
    }
}
