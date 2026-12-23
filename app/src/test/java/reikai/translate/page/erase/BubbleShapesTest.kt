package reikai.translate.page.erase

import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import reikai.translate.page.image.Box
import reikai.translate.page.image.Point

class BubbleShapesTest {

    // A 320 x 200 page of mid-grey art; a white bubble at 50..150 x 40..140 inside a 3 px black outline, a dark
    // column of lettering in it at 80..90 x 60..120, and the detector's box just inside the outline; a white
    // caption at 203..277 x 23..77 framed in black on the art; a plain light patch of art (a shirt) at 10..120 x
    // 150..195, and a lighter one at 160..300 x 150..195 behind a white-outlined stroke at 225..231; the detector found
    // no bubble round any but the first
    private val width = 320
    private val gray = IntArray(width * 200) { 150 }.also { g ->
        fun fill(l: Int, t: Int, r: Int, b: Int, v: Int) {
            for (y in t until b) for (x in l until r) g[y * width + x] = v
        }
        fill(47, 37, 153, 143, 0)
        fill(50, 40, 150, 140, 255)
        fill(80, 60, 90, 120, 30)
        fill(200, 20, 280, 80, 0)
        fill(203, 23, 277, 77, 255)
        fill(10, 150, 120, 195, 220)
        fill(160, 150, 300, 195, 225)
        fill(225, 160, 231, 185, 255)
    }
    private val shapes =
        BubbleShapes(gray, BooleanArray(width * 200), width, 200, listOf(Box(52, 42, 148, 138)), emptyList())

    @ParameterizedTest(name = "{0}")
    @CsvSource(
        delimiter = '|',
        textBlock = """
        a point on the bubble's paper     | 60, 50   | 52, 42, 148, 138  | true  | true  | true  | false
        the box's middle, no point        | ''       | 52, 42, 148, 138  | true  | true  | true  | false
        a point on the bubble's lettering | 85, 90   | 52, 42, 148, 138  | true  | true  | true  | false
        a point where no bubble is        | 250, 150 | 52, 42, 148, 138  | false | false | false | false
        a caption's box, no bubble there  | ''       | 205, 25, 275, 75  | false | false | false | true
        a box on plain light art          | ''       | 30, 160, 100, 190 | false | false | false | false
        a box on outlined lettering       | ''       | 170, 155, 290, 190 | false | false | false | false""",
    )
    fun `a shape is the detected bubble's paper out to its outline, or a caption's flat white paper, never art`(
        case: String,
        point: String,
        box: String,
        paper: Boolean,
        lettering: Boolean,
        outline: Boolean,
        caption: Boolean,
    ) {
        val at = point.takeIf { it.isNotBlank() }?.split(",")?.map { it.trim().toInt() }?.let { Point(it[0], it[1]) }
        val b = box.split(",").map { it.trim().toInt() }

        val shape = shapes.cut(Box(b[0], b[1], b[2], b[3]), at)

        assertSoftly {
            withClue("the paper past the detector's box") { shape[51, 90] shouldBe paper }
            withClue("a stroke of lettering") { shape[85, 90] shouldBe lettering }
            withClue("the outline") { shape[49, 90] shouldBe outline }
            withClue("the caption's paper") { shape[240, 50] shouldBe caption }
            withClue("the art beside the bubble") { shape[160, 90] shouldBe false }
            withClue("the plain light art") { shape[60, 175] shouldBe false }
            withClue("the art behind outlined lettering") { shape[250, 175] shouldBe false }
        }
    }

    // Two balloons joined with no outline between them, one white paper at 50..250 x 40..140, each detected apart: a
    // balloon's shape stops where its paper runs into the other's box (past its own, no other: the first test)
    @ParameterizedTest(name = "{0}")
    @CsvSource(
        delimiter = '|',
        textBlock = """
        the right balloon's own paper            | 200 | false | true
        past its box, in the left balloon's box  | 146 | false | false
        past its box, in a box holding its own   | 146 | true  | true""",
    )
    fun `a joined balloon's shape stops at the other balloon's box`(
        case: String,
        x: Int,
        around: Boolean,
        held: Boolean,
    ) {
        val joinedGray = IntArray(width * 200) { 150 }.also { g ->
            for (y in 37 until 143) for (px in 47 until 253) g[y * width + px] = 0
            for (y in 40 until 140) for (px in 50 until 250) g[y * width + px] = 255
        }
        // The other box beside this one, or round it as a big balloon's is round a small one drawn in it
        val other = if (around) Box(52, 40, 250, 140) else Box(52, 42, 151, 138)
        val boxes = listOf(other, Box(152, 42, 248, 138))
        val shape = BubbleShapes(
            joinedGray,
            BooleanArray(width * 200),
            width,
            200,
            boxes,
            emptyList(),
        ).cut(boxes[1], Point(200, 90))

        shape[x, 90] shouldBe held
    }

    // A 400 x 300 page: a panel's white paper between borders at 46..50 and 250..254, mid-grey art above and below; a
    // bubble at 120 onwards closed on its left by a dashed line (8 px dashes, 4 px gaps), the panel's paper past it;
    // in the bubble a figure outlined in black at 140..200 x 170..230, a small mark at 160..172 x 80..92, a figure at
    // 196..252 x 60..116 over a column of lettering at 240..260 x 80..200, and a second column at 340..352, 50..250,
    // whose glyphs lie 6 px apart; the detector's box is the bubble's left part
    private val dashedWidth = 400
    private val dashedText = BooleanArray(dashedWidth * 300)
    private val dashedGray = IntArray(dashedWidth * 300) { 150 }.also { g ->
        fun fill(l: Int, t: Int, r: Int, b: Int, v: Int) {
            for (y in t until b) for (x in l until r) g[y * dashedWidth + x] = v
        }
        fun figure(l: Int, t: Int, r: Int, b: Int) {
            fill(l, t, r, b, 0)
            fill(l + 2, t + 2, r - 2, b - 2, 230)
        }
        fill(0, 46, 400, 254, 0)
        fill(0, 50, 400, 250, 255)
        for (y in 50 until 250) if (y % 12 < 8) fill(120, y, 122, y + 1, 0)
        figure(140, 170, 200, 230)
        fill(160, 80, 172, 92, 0)
        figure(196, 60, 252, 116)
        for ((l, r) in listOf(240 to 260, 340 to 352)) {
            for (y in 50 until 250) {
                if (l == 240 && y !in 80 until 200) continue
                for (x in l until r) dashedText[y * dashedWidth + x] = true
                if (y % 12 < 6) fill(l, y, r, y + 1, 20)
            }
        }
    }
    private val dashed = BubbleShapes(
        dashedGray,
        dashedText,
        dashedWidth,
        300,
        listOf(Box(122, 50, 360, 250)),
        emptyList(),
    )
        .cut(Box(122, 50, 360, 250), Point(300, 150))

    @ParameterizedTest(name = "{0}")
    @CsvSource(
        delimiter = '|',
        textBlock = """
        the bubble's paper                           | 130, 150 | true
        the panel's paper past the dashes            | 113, 150 | false
        a figure's paper, a drawing                  | 170, 200 | false
        a small mark, a glyph the detector missed    | 166, 86  | true
        a figure over lettering                      | 210, 90  | true
        paper beside lettering at the window's edge  | 365, 150 | true""",
    )
    fun `a dashed bubble's shape stops at its dashes and leaves out a drawing, never a mark or text`(
        case: String,
        point: String,
        inShape: Boolean,
    ) {
        val (x, y) = point.split(",").map { it.trim().toInt() }

        dashed[x, y] shouldBe inShape
    }

    // A 320 x 200 page of light art (180, a yellowed page's wall); two balloons of aged paper (212) in 3 px black
    // outlines at 20..100 and 120..200 x 20..120, each lettered at 55..65 or 155..165 x 40..100, the second's outline
    // open 6 px wide at 64..70 onto the art past it; and open page margin (215) from 140 down with a narration column at
    // 150..160 x 150..190. The detector found text on the art round each, the second's box running on over the art
    private val agedWidth = 320
    private val agedText = BooleanArray(agedWidth * 200)
    private val agedGray = IntArray(agedWidth * 200) { 180 }.also { g ->
        fun fill(l: Int, t: Int, r: Int, b: Int, v: Int) {
            for (y in t until b) for (x in l until r) g[y * agedWidth + x] = v
        }
        for (l in listOf(20, 120)) {
            fill(l, 20, l + 80, 120, 0)
            fill(l + 3, 23, l + 77, 117, 212)
            fill(l + 35, 40, l + 45, 100, 30)
            for (y in 40 until 100) for (x in l + 35 until l + 45) agedText[y * agedWidth + x] = true
        }
        fill(197, 64, 200, 70, 212)
        fill(0, 140, 320, 200, 215)
        fill(150, 150, 160, 190, 30)
        for (y in 150 until 190) for (x in 150 until 160) agedText[y * agedWidth + x] = true
        // Dark art at 230..300 x 145..195, lettered at 262..268 x 160..180 with a 3 px light edge round it
        fill(230, 145, 300, 195, 40)
        fill(259, 157, 271, 183, 230)
        fill(262, 160, 268, 180, 20)
        for (y in 160 until 180) for (x in 262 until 268) agedText[y * agedWidth + x] = true
    }
    private val closed = Box(24, 24, 96, 116)
    private val tailed = Box(124, 24, 260, 116)
    private val column = Box(140, 145, 170, 195)
    private val edged = Box(255, 153, 275, 187)

    @ParameterizedTest(name = "{0}")
    @CsvSource(
        delimiter = '|',
        textBlock = """
        a closed balloon in a box on the art      | closed | true  | false | 40, 30  | true  | true
        a closed balloon, no box on the art       | closed | false | false | 40, 30  | false | false
        a closed balloon the detector found       | closed | false | true  | 40, 30  | true  | true
        a balloon open on the art by a neck       | tailed | true  | false | 140, 30 | true  | true
        a column on the open page margin          | column | true  | false | 200, 170 | false | false
        lettering edged in light on dark art      | edged  | true  | false | 260, 158 | false | false""",
    )
    fun `a box of text on the art gives a balloon's shape only where ink closes its paper in`(
        case: String,
        which: String,
        onArt: Boolean,
        detected: Boolean,
        point: String,
        paper: Boolean,
        found: Boolean,
    ) {
        val box = mapOf("closed" to closed, "tailed" to tailed, "column" to column, "edged" to edged).getValue(which)
        val (x, y) = point.split(",").map { it.trim().toInt() }
        val shapes = BubbleShapes(
            agedGray,
            agedText,
            agedWidth,
            200,
            listOf(closed).filter { detected },
            listOf(closed, tailed, column, edged).filter { onArt },
        )

        val shape = shapes.cut(box, null)

        shape[x, y] shouldBe paper
        // Never the art between the balloons or past the second's opening
        shape[110, 70] shouldBe false
        shape[230, 70] shouldBe false
        shapes.found(box, null) shouldBe found
    }
}
