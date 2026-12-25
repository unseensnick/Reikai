package reikai.translate.page.erase

import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.matchers.doubles.plusOrMinus
import io.kotest.matchers.ints.shouldBeLessThan
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import reikai.translate.TranslationPlanning
import reikai.translate.page.PageBox
import reikai.translate.page.PagePipeline
import reikai.translate.page.PageRead
import reikai.translate.page.PageRecord
import reikai.translate.page.PageRegion
import reikai.translate.page.RegionKind
import reikai.translate.page.Seams
import reikai.translate.page.StripTiles
import reikai.translate.page.image.Box
import reikai.translate.page.image.Mask
import reikai.translate.page.image.Point
import reikai.translate.page.image.Raster
import reikai.translate.page.onPage
import kotlin.math.abs
import kotlin.math.hypot

/**
 * The erase's promise on drawn pages: lettering goes, and nothing the artist drew around it does. Its rules one by one,
 * the layers that keep an outline the bubble's shape runs into among them, are checked against the spike's own erase on real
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

    // As a bubble's shape is cut: its paper, up to the outline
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
        // The shape is the bubble, whatever it is asked; not a raw page, whose sweep would take the text without it
        val erase = PageErase(gray, core, width, height, raw = false) { _, _ -> shape(::disk) }

        val result = erase.run(listOf(EraseRegion(Box(462, 450, 538, 550), "こんにちは", "Hello")))

        val textLeft = count { x, y -> text(x, y) && !result.erase[y * width + x] }
        val outlineTaken = count { x, y -> ring(x, y) && result.erase[y * width + x] }
        result.letters.single().bubble shouldBe 1
        textLeft shouldBe 0
        outlineTaken shouldBe 0
    }

    @ParameterizedTest(name = "the shapes leave drawings out: {0}")
    @CsvSource("true", "false")
    fun `a drawing a bubble's shape leaves out is kept and handed to the lettering, a hole in SAM's is not`(
        leaves: Boolean,
    ) {
        // A dark figure in the bubble beside its lettering, the shape holed round it
        val figure = { x: Int, y: Int -> x in 220 until 250 && y in 210 until 240 }
        val gray = IntArray(width * height) {
            val x = it % width
            val y = it / width
            if (ring(x, y) || text(x, y) || figure(x, y)) 20 else 245
        }
        val shapes = object : Segmenter {
            override fun cut(box: Box, point: Point?) = shape { x, y -> disk(x, y) && !figure(x, y) }
            override val leavesDrawings = leaves
        }

        val result = PageErase(gray, core, width, height, raw = false, shapes = shapes)
            .run(listOf(EraseRegion(Box(462, 450, 538, 550), "こんにちは", "Hello")))

        val figureErased = count { x, y -> figure(x, y) && result.erase[y * width + x] }
        val figureHanded = count { x, y -> figure(x, y) && result.drawings[y * width + x] }
        val textLeft = count { x, y -> text(x, y) && !result.erase[y * width + x] }
        (figureErased == 0) shouldBe leaves
        (figureHanded == 900) shouldBe leaves
        textLeft shouldBe 0
    }

    @ParameterizedTest(name = "columns {0} wide, the shapes stop at the outline: {1}")
    @CsvSource("70, true, true", "70, false, false", "20, true, true", "20, false, true")
    fun `text run to a bubble's outline is part of its shape, however wide the columns`(
        wide: Int,
        leaves: Boolean,
        whole: Boolean,
    ) {
        // Columns of text from a large bubble's top outline down to its middle: the paper round them is a U, its gap
        // wider than the closing reaches unless the columns are narrow
        val big = { x: Int, y: Int -> hypot(x - 200.0, y - 200.0) < 100.0 }
        val outline = { x: Int, y: Int -> hypot(x - 200.0, y - 200.0) in 100.0..104.0 }
        val xs = 200 - wide / 2 until 200 + wide / 2
        val columns = { x: Int, y: Int -> x in xs && y in 104 until 200 }
        val gray = IntArray(width * height) {
            val x = it % width
            val y = it / width
            when {
                outline(x, y) || (columns(x, y) && (x / 4 + y / 4) % 2 == 0) -> 20
                // A toned panel round the bubble, as the columns' surroundings are on a real page
                !big(x, y) -> 120
                else -> 245
            }
        }
        val shapes = object : Segmenter {
            override fun cut(box: Box, point: Point?) = shape(big)
            override val leavesDrawings = leaves
        }
        // The model boxes a little paper below the columns, where the shape is asked from
        val box = Box(1000 * xs.first / width, 260, 1000 * (xs.last + 1) / width, 600)

        val result = PageErase(gray, mask(columns), width, height, raw = false, shapes = shapes)
            .run(listOf(EraseRegion(box, "これは他の先進諸国に", "This is not inferior")))

        val label = result.letters.single().bubble
        val held = count { x, y -> big(x, y) && result.labels[y * width + x] == label }
        // Lettered as the whole bubble, not a U of paper round the text nor no bubble at all
        (label != 0 && held >= 0.9 * count(big)) shouldBe whole
    }

    @Test
    fun `a bubble inside a bubble is never taken for the outer one's drawing`() {
        // A small bubble with its own lettering in the middle of a larger one lettered above and below it; the shapes
        // hold the small one whole in the larger, as its lettering fills that hole
        val inner = { x: Int, y: Int -> hypot(x - 200.0, y - 200.0) < 25.0 }
        val innerRing = { x: Int, y: Int -> hypot(x - 200.0, y - 200.0) in 25.0..27.0 }
        val lines = listOf(
            (192 until 208) to (192 until 208),
            (185 until 215) to (140 until 160),
            (185 until 215) to (240 until 260),
        )
        val lettered = { x: Int, y: Int -> lines.any { (xs, ys) -> x in xs && y in ys && (x / 4 + y / 4) % 2 == 0 } }
        val core = mask { x, y -> lines.any { (xs, ys) -> x in xs && y in ys } }
        val gray = IntArray(width * height) {
            val x = it % width
            val y = it / width
            if (ring(x, y) || innerRing(x, y) || lettered(x, y)) 20 else 245
        }
        val shapes = object : Segmenter {
            override fun cut(box: Box, point: Point?): Mask {
                val at = point ?: Point((box.left + box.right) / 2, (box.top + box.bottom) / 2)
                return if (inner(at.x, at.y)) shape { x, y -> inner(x, y) } else shape(::disk)
            }
            override val leavesDrawings = true
        }

        val result = PageErase(gray, core, width, height, raw = false, shapes = shapes).run(
            listOf(
                EraseRegion(Box(480, 480, 520, 520), "やあ", "Hi"),
                EraseRegion(Box(462, 350, 538, 400), "こんにちは", "Hello"),
                EraseRegion(Box(462, 600, 538, 650), "さようなら", "Bye"),
            ),
        )

        count { x, y -> inner(x, y) && result.drawings[y * width + x] } shouldBe 0
        result.letters.map { it.lettering }.toSet() shouldBe setOf("Hi", "Hello", "Bye")
    }

    /** The caption font reaches a caption whichever way its text is lettered: in its bubble's shape or on the art. */
    @ParameterizedTest(name = "{0}")
    @CsvSource("in a bubble", "on the art")
    fun `a region answered as a caption is lettered as a caption`(where: String) {
        val inBubble = where == "in a bubble"
        // On the art, a raw page whose shapes hold nothing
        val erase = { gray: IntArray ->
            PageErase(gray, core, width, height, raw = !inBubble) { _, _ -> shape { x, y -> inBubble && disk(x, y) } }
        }
        val gray = IntArray(width * height) {
            if (ring(it % width, it / width) || text(it % width, it / width)) 20 else 245
        }

        val result = erase(gray).run(
            listOf(EraseRegion(Box(462, 450, 538, 550), "こんにちは", "Hello", whole = !inBubble, caption = true)),
        )

        result.letters.single().caption shouldBe true
    }

    @Test
    fun `Erase around text reaches less past a caption on Less than on Normal, and further on More`() {
        val gray = IntArray(width * height) { if (text(it % width, it / width)) 20 else 245 }
        val erased = TranslationPlanning.ERASE_AROUND.mapValues { (_, grow) ->
            PageErase(gray, core, width, height, raw = true, grow = grow) { _, _ -> shape { _, _ -> false } }
                .run(listOf(EraseRegion(Box(462, 450, 538, 550), "こんにちは", "Hello", whole = true)))
                .erase.count { it }
        }

        erased.getValue("less") shouldBeLessThan erased.getValue("normal")
        erased.getValue("normal") shouldBeLessThan erased.getValue("more")
    }

    @ParameterizedTest(name = "\"{0}\" beside \"{1}\"")
    @CsvSource(
        "I said no, No",
        "Father said we have to leave now!, We have to leave now!",
        "...We have to leave now!, We have to leave now!",
        "他不知道我们要去哪里, 知道我们要去哪里",
    )
    fun `a region keeps all its words, a neighbour's whole line among them`(english: String, neighbour: String) {
        val gray = IntArray(width * height) { if (text(it % width, it / width)) 20 else 245 }
        val erase = PageErase(gray, core, width, height, raw = false) { _, _ -> shape { _, _ -> false } }

        val result = erase.run(
            listOf(
                EraseRegion(Box(462, 450, 538, 550), "こんにちは", english),
                EraseRegion(Box(100, 100, 150, 150), "やあ", neighbour),
            ),
        )

        result.letters.single { it.from == listOf(0) }.lettering shouldBe english
    }

    @Test
    fun `a bubble's outline stays under a caption cleaned after it, whatever was cleaned before`() {
        val gray = IntArray(width * height) { if (ring(it % width, it / width)) 20 else 245 }
        val columns = mask { x, y ->
            text(x, y) || (x in 40 until 60 && y in 40 until 60) || (x in 280 until 310 && y in 190 until 210)
        }
        val before = EraseRegion(Box(100, 100, 150, 150), "まえ", "Before")
        val crossing = listOf(
            EraseRegion(Box(462, 450, 538, 550), "こんにちは", "Hello"),
            EraseRegion(Box(645, 475, 775, 525), "あと", "After"),
        )
        fun outlineTaken(regions: List<EraseRegion>): Int {
            val erase = PageErase(gray, columns, width, height, raw = false) { box, _ ->
                shape { x, y -> box.holds(200, 200) && disk(x, y) }
            }.run(regions).erase
            return count { x, y -> ring(x, y) && erase[y * width + x] }
        }

        outlineTaken(listOf(before) + crossing) shouldBe outlineTaken(crossing)
    }

    @ParameterizedTest(name = "box read round all its text: {0}")
    @CsvSource("true", "false")
    fun `a box read round all of its text is erased whole, not shrunk to the glyph the detector found`(whole: Boolean) {
        // A line of eight glyphs on mid-grey art at 100..260 x 100..120, the detector finding only the first
        val glyphs = { x: Int, y: Int -> x in 100 until 260 && y in 100 until 120 && x % 20 in 4 until 16 }
        val core = mask { x, y -> x in 100 until 120 && y in 100 until 120 }
        val gray = IntArray(width * height) { if (glyphs(it % width, it / width)) 20 else 150 }
        val erase = PageErase(gray, core, width, height, raw = true) { _, _ -> shape { _, _ -> false } }

        val result = erase.run(listOf(EraseRegion(Box(250, 250, 650, 300), "攜手同心共渡難關", "Together", whole = whole)))

        val lastGlyphsLeft = count { x, y -> glyphs(x, y) && x >= 200 && !result.erase[y * width + x] }
        (lastGlyphsLeft == 0) shouldBe whole
    }

    @Test
    fun `a raw bubble boxed over only the foot of its column is still a bubble`() {
        // A tall bubble with a column down its left side; the model's box covers the column's lower third and runs on
        // below and to the right of it, and the bubble's shape leaves the column out, as on a real page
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
    @CsvSource("paper, true", "art, false")
    fun `a bubble's last line the shape left out is erased only on the bubble's paper`(under: String, erased: Boolean) {
        // A long first line and a short second one in a round bubble; the shape stops above the second line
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
        (secondLeft == 0) shouldBe erased
    }

    @Test
    fun `a bubble line's strokes past a notch in the shape go, though the shape holds its core`() {
        // The lettering's tops run above the detector's core, and the shape is notched over the right half of them
        val core = mask { x, y -> x in 185 until 215 && y in 186 until 220 }
        val strokes = { x: Int, y: Int -> x in 185 until 215 && y in 182 until 220 && (x / 4 + y / 4) % 2 == 0 }
        val gray = IntArray(width * height) {
            if (ring(it % width, it / width) ||
                strokes(it % width, it / width)
            ) {
                20
            } else {
                245
            }
        }
        val erase = PageErase(gray, core, width, height, raw = false) { _, _ ->
            shape { x, y -> disk(x, y) && !(x >= 200 && y < 185) }
        }

        val result = erase.run(listOf(EraseRegion(Box(462, 450, 538, 550), "こんにちは", "Hello")))

        result.letters.single().bubble shouldBe 1
        count { x, y -> strokes(x, y) && !result.erase[y * width + x] } shouldBe 0
    }

    @ParameterizedTest(name = "an outline between the columns: {0}")
    @CsvSource("false, true", "true, false")
    fun `a raw caption's next column just past its block goes, a sign and art beside it stay`(
        outlined: Boolean,
        erased: Boolean,
    ) {
        // Two columns 35 px apart, past the two glyphs that join lines into a block, the sentence's last glyph carried
        // to the head of a third just outside the model's box, a sign further below, and art beside them outside it
        val first = { x: Int, y: Int -> x in 195 until 210 && y in 100 until 290 }
        val second = { x: Int, y: Int -> x in 145 until 160 && y in 110 until 280 }
        val carried = { x: Int, y: Int -> x in 115 until 126 && y in 110 until 121 }
        val sign = { x: Int, y: Int -> x in 140 until 220 && y in 345 until 360 }
        val art = { x: Int, y: Int -> x in 240 until 255 && y in 100 until 290 }
        // Glyph-sized marks, not one long stroke, which the erase keeps as a panel border
        val ink = { x: Int, y: Int ->
            carried(x, y) || ((first(x, y) || second(x, y) || sign(x, y) || art(x, y)) && x % 18 < 12 && y % 18 < 12)
        }
        val outline = { x: Int, y: Int -> outlined && x in 175 until 178 && y in 60 until 330 }
        val core = mask { x, y -> first(x, y) || second(x, y) || carried(x, y) || sign(x, y) || art(x, y) }
        val gray = IntArray(width * height) {
            if (ink(it % width, it / width) ||
                outline(it % width, it / width)
            ) {
                20
            } else {
                230
            }
        }
        val erase = PageErase(gray, core, width, height, raw = true) { _, _ -> shape { _, _ -> false } }

        val result = erase.run(listOf(EraseRegion(Box(337, 237, 575, 950), "ヒメノアト\nカレルコノハ", "The princess")))

        val left = count { x, y -> (second(x, y) || carried(x, y)) && ink(x, y) && !result.erase[y * width + x] }
        (left == 0) shouldBe erased
        count { x, y -> sign(x, y) && result.erase[y * width + x] } shouldBe 0
        count { x, y -> art(x, y) && x >= 250 && result.erase[y * width + x] } shouldBe 0
    }

    @ParameterizedTest(name = "{0}: {3}")
    @CsvSource(
        "two columns side by side, 195;100;210;290, 145;110;160;280, true",
        "a sign across the column's foot, 195;100;210;290, 140;345;220;360, false",
        "a line across the column, 195;100;210;290, 150;200;260;215, false",
        "a column alongside under half of it, 195;100;210;290, 145;220;160;410, false",
        "a column four widths away, 195;100;210;290, 120;100;135;290, false",
        "a column four of the thinner's widths away, 195;100;210;290, 105;100;135;290, false",
        "two lines one over the other, 100;100;290;115, 110;140;280;155, true",
        "a single glyph at the head of the next column, 234;1052;244;1060, 276;1053;293;1355, true",
    )
    fun `two lines read as one text's columns when parallel, alongside and close`(
        case: String,
        a: String,
        b: String,
        same: Boolean,
    ) {
        fun box(s: String) = s.split(';').map(String::toInt).let { Box(it[0], it[1], it[2], it[3]) }

        sameText(box(a), box(b)) shouldBe same
    }

    @ParameterizedTest(name = "outline drawn: {0}")
    @CsvSource("true, 1", "false, 0")
    fun `a shape cut short of half its text is a bubble only when an outline closes it`(
        drawn: Boolean,
        bubble: Int,
    ) {
        // Two lines of one size; the shape stops between them, so the second line's text lies outside it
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

    // Aged paper (212, or toned 184 to 240 across): a round balloon closed by its outline, its model box round it, or a
    // square of paper with no outline, its model box inside it; lettered by detected text that leaves only a strip of
    // paper at the sides (edge to edge) or a short line in the middle
    @ParameterizedTest(name = "{0}")
    @CsvSource(
        delimiter = '|',
        textBlock = """
        edge to edge, the detector's bubble        | 177, 172, 223, 228 | true  | false | true  | true  | 212
        edge to edge, paper a box fell back to     | 177, 172, 223, 228 | true  | false | false | false |
        a short line, the detector's bubble        | 195, 190, 205, 210 | true  | false | true  | true  |
        edge to edge, no outline closing it        | 172, 166, 228, 234 | false | false | true  | true  |
        edge to edge, toned paper                  | 177, 172, 223, 228 | true  | true  | true  | true  |""",
    )
    fun `a balloon lettered edge to edge is a bubble only where the detector found one, its paper's grey handed on`(
        case: String,
        lettering: String,
        outlined: Boolean,
        toned: Boolean,
        found: Boolean,
        bubble: Boolean,
        wiped: Int?,
    ) {
        val (l, t, r, b) = lettering.split(",").map { it.trim().toInt() }
        val ball = { x: Int, y: Int -> hypot(x - 200.0, y - 200.0) < 40.0 }
        val square = { x: Int, y: Int -> x in 160 until 240 && y in 160 until 240 }
        val core = mask { x, y -> x in l until r && y in t until b }
        val gray = IntArray(width * height) {
            val x = it % width
            val y = it / width
            when {
                outlined && hypot(x - 200.0, y - 200.0) in 40.0..43.0 -> 20
                core[it] && (x / 4 + y / 4) % 2 == 0 -> 30
                toned && ball(x, y) -> 212 + (x - 200) * 28 / 40
                else -> 212
            }
        }
        val shapes = object : Segmenter {
            override fun cut(box: Box, point: Point?) = shape(if (outlined) ball else square)
            override val leavesDrawings = true
            override fun found(box: Box, point: Point?) = found
        }
        val box = if (outlined) Box(392, 392, 608, 608) else Box(425, 425, 575, 575)

        val result = PageErase(gray, core, width, height, raw = false, shapes = shapes)
            .run(listOf(EraseRegion(box, "シイタモママヤ", "Shiitamo")))

        val label = result.letters.single().bubble
        (label != 0) shouldBe bubble
        result.wiped[label] shouldBe wiped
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

    @ParameterizedTest(name = "in a bubble: {0}")
    @CsvSource("true", "false")
    fun `a letter names the region it came from by its place in what the erase was given`(inBubble: Boolean) {
        val gray = IntArray(width * height) {
            val x = it % width
            val y = it / width
            when {
                text(x, y) || (inBubble && ring(x, y)) -> 20
                inBubble -> 245
                else -> 150 + (x * 7 + y * 13) % 40
            }
        }
        val erase = PageErase(gray, core, width, height, raw = false) { _, _ ->
            if (inBubble) shape(::disk) else Mask.empty(width, height)
        }
        val box = if (inBubble) Box(462, 450, 538, 550) else Box(425, 400, 575, 600)

        // The first has no size on the page, so the erase drops it before any letter is made
        val result = erase.run(listOf(EraseRegion(Box(0, 0, 0, 0), "あ", "Ah"), EraseRegion(box, "看板", "Sign")))

        result.letters.single().from shouldBe listOf(1)
    }

    @Test
    fun `a region the reader listed twice over the same spot is lettered once, as the first`() {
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
        val box = Box(462, 450, 538, 550)

        val result = erase.run(listOf(EraseRegion(box, "こんにちは", "Hello"), EraseRegion(box, "こんにちは", "Hello")))

        result.letters.map { it.from } shouldBe listOf(listOf(0))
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

    @ParameterizedTest(name = "{0}")
    @CsvSource(
        delimiter = '|',
        textBlock = """
        a sign drawn into the scene stays, with its text read twice | true  | Demon Hall
        the same sign unflagged is erased and lettered as a caption | false | ''""",
    )
    fun `lettering drawn into the scene is left as drawn and handed on for a note`(
        case: String,
        drawing: Boolean,
        noted: String,
    ) {
        // A sign's strokes on mid-grey art, its detected line running past the reader's box and its strokes a little
        // past the line, and a caption's close enough for its sweep to reach the sign
        val sign = { x: Int, y: Int -> x in 100 until 178 && y in 100 until 130 && (x / 4 + y / 4) % 2 == 0 }
        val caption = { x: Int, y: Int -> x in 195 until 225 && y in 100 until 130 && (x / 4 + y / 4) % 2 == 0 }
        val core = mask { x, y -> (x in 100 until 172 || x in 195 until 225) && y in 100 until 130 }
        val gray = IntArray(width * height) {
            if (sign(it % width, it / width) ||
                caption(it % width, it / width)
            ) {
                20
            } else {
                150
            }
        }
        val erase = PageErase(gray, core, width, height, raw = true) { _, _ -> shape { _, _ -> false } }
        // A big caption round the whole sign is no copy of it, the small box within it is
        val result = erase.run(
            listOf(
                EraseRegion(Box(250, 250, 400, 325), "天魔殿", "Demon Hall", drawing = drawing),
                EraseRegion(Box(262, 255, 390, 320), "天魔殿", "Heavenly Demon"),
                EraseRegion(Box(487, 250, 562, 325), "こんにちは", "Hello"),
                EraseRegion(Box(200, 200, 450, 400), "大きい字", "Big"),
            ),
        )

        val signErased = count { x, y -> sign(x, y) && result.erase[y * width + x] }
        val lettered = result.letters.map { it.lettering }.toSet()
        (signErased == 0) shouldBe drawing
        result.drawn.joinToString { it.lettering } shouldBe noted
        ("Demon Hall" in lettered) shouldBe !drawing
        ("Heavenly Demon" in lettered) shouldBe !drawing
        ("Hello" in lettered) shouldBe true
        ("Big" in lettered) shouldBe true
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(
        "the reader boxed its top, 350",
        "the reader boxed it whole, 875",
    )
    fun `a drawn column is kept whole, and a region on its foot is not lettered`(case: String, signBottom: Int) {
        // A long vertical column drawn on mid-grey art, its detected line 300 px; the sign's box covers its top 90 px or
        // all of it, a short region's box its foot and the art beside it, and a caption beside the foot is close enough for its sweep to reach it
        val column = { x: Int, y: Int -> x in 200 until 230 && y in 50 until 350 && (x / 4 + y / 4) % 2 == 0 }
        val caption = { x: Int, y: Int -> x in 245 until 275 && y in 280 until 310 && (x / 4 + y / 4) % 2 == 0 }
        val core = mask { x, y ->
            (x in 200 until 230 && y in 50 until 350) || (x in 245 until 275 && y in 280 until 310)
        }
        val gray = IntArray(width * height) {
            if (column(it % width, it / width) || caption(it % width, it / width)) 20 else 150
        }
        val erase = PageErase(gray, core, width, height, raw = true) { _, _ -> shape { _, _ -> false } }

        val result = erase.run(
            listOf(
                EraseRegion(Box(488, 125, 588, signBottom), "金龜", "Golden Turtle", drawing = true),
                EraseRegion(Box(375, 625, 600, 850), "후...", "Huff..."),
                EraseRegion(Box(600, 687, 700, 787), "こんにちは", "Hello"),
            ),
        )

        val columnErased = count { x, y -> x in 200 until 230 && y in 50 until 350 && result.erase[y * width + x] }
        val lettered = result.letters.map { it.lettering }.toSet()
        columnErased shouldBe 0
        ("Huff..." in lettered) shouldBe false
        ("Hello" in lettered) shouldBe true
        result.drawn.map { it.lettering } shouldBe listOf("Golden Turtle")
        result.drawn.single().ink.let { it.distinct().size shouldBe it.size }
    }

    @Test
    fun `a bubble's text between a wide sign's columns is still cleaned and lettered`() {
        // A sign of two thin columns far apart, its box over both; a bubble's line between them, the bubble's box half
        // outside the sign's, so it is no part of it
        val ink = { x: Int, y: Int ->
            ((x in 60 until 80 || x in 320 until 340) && y in 100 until 300) ||
                (x in 180 until 220 && y in 230 until 270)
        }
        val core = mask(ink)
        val gray = IntArray(width * height) { if (ink(it % width, it / width) && (it % 4 < 2)) 20 else 150 }
        val erase = PageErase(gray, core, width, height, raw = true) { _, _ -> shape { _, _ -> false } }

        val result = erase.run(
            listOf(
                EraseRegion(Box(125, 250, 875, 750), "天魔殿", "Demon Hall", drawing = true),
                EraseRegion(Box(375, 550, 625, 1000), "こんにちは", "Hello"),
            ),
        )

        result.letters.map { it.lettering } shouldBe listOf("Hello")
    }

    @Test
    fun `a sign boxed over part of a blob merged with dialogue leaves the dialogue cleaned and lettered`() {
        // One detected line 200 x 80 px, not three times as long as thick: a sound effect and dialogue the detector
        // merged. The sign's box lies wholly on its left half, the dialogue's box covers just under half the line
        val blob = { x: Int, y: Int -> x in 100 until 300 && y in 160 until 240 && (x / 4 + y / 4) % 2 == 0 }
        val core = mask { x, y -> x in 100 until 300 && y in 160 until 240 }
        val gray = IntArray(width * height) { if (blob(it % width, it / width)) 20 else 150 }
        val erase = PageErase(gray, core, width, height, raw = true) { _, _ -> shape { _, _ -> false } }

        val result = erase.run(
            listOf(
                EraseRegion(Box(250, 425, 500, 575), "ドン", "Bang", drawing = true),
                EraseRegion(Box(510, 400, 750, 600), "旦那", "Hey, mister"),
            ),
        )

        val dialogueLeft = count { x, y -> x >= 210 && blob(x, y) && !result.erase[y * width + x] }
        val lettered = result.letters.map { it.lettering }.toSet()
        ("Hey, mister" in lettered) shouldBe true
        dialogueLeft shouldBe 0
    }

    @Test
    fun `a sign boxed over a column's top another region boxes whole leaves that region cleaned and lettered`() {
        // The same 300 px column as a sign's, but a caption's box holds all of it: the line is the caption's text
        val column = { x: Int, y: Int -> x in 200 until 230 && y in 50 until 350 && (x / 4 + y / 4) % 2 == 0 }
        val core = mask { x, y -> x in 200 until 230 && y in 50 until 350 }
        val gray = IntArray(width * height) { if (column(it % width, it / width)) 20 else 150 }
        val erase = PageErase(gray, core, width, height, raw = true) { _, _ -> shape { _, _ -> false } }

        val result = erase.run(
            listOf(
                EraseRegion(Box(488, 125, 588, 350), "金龜", "Golden Turtle", drawing = true),
                EraseRegion(Box(475, 100, 600, 900), "金龜殿下", "Hail the turtle king"),
            ),
        )

        val captionLeft = count { x, y -> y >= 150 && column(x, y) && !result.erase[y * width + x] }
        val lettered = result.letters.map { it.lettering }.toSet()
        ("Hail the turtle king" in lettered) shouldBe true
        captionLeft shouldBe 0
    }

    @ParameterizedTest(name = "left out: {0}, unread: {1}")
    @CsvSource("true, false", "true, true", "false, false")
    fun `a kind left as drawn keeps its pixels beside a caption's sweep, with no lettering and no note`(
        leftOut: Boolean,
        unread: Boolean,
    ) {
        // A sound effect's strokes on mid-grey art, a caption close enough for its sweep to reach them
        val sfx = { x: Int, y: Int -> x in 100 until 178 && y in 100 until 130 && (x / 4 + y / 4) % 2 == 0 }
        val caption = { x: Int, y: Int -> x in 195 until 225 && y in 100 until 130 && (x / 4 + y / 4) % 2 == 0 }
        val core = mask { x, y -> (x in 100 until 172 || x in 195 until 225) && y in 100 until 130 }
        val gray = IntArray(width * height) {
            if (sfx(it % width, it / width) || caption(it % width, it / width)) 20 else 150
        }
        val erase = PageErase(gray, core, width, height, raw = true) { _, _ -> shape { _, _ -> false } }

        val result = erase.run(
            listOf(
                EraseRegion(Box(250, 250, 400, 325), "ドドド", "Rumble", leftOut = leftOut, unread = unread),
                EraseRegion(Box(487, 250, 562, 325), "こんにちは", "Hello"),
            ),
        )

        val sfxErased = count { x, y -> sfx(x, y) && result.erase[y * width + x] }
        val lettered = result.letters.map { it.lettering }.toSet()
        (sfxErased == 0) shouldBe leftOut
        ("Rumble" in lettered) shouldBe !leftOut
        ("Hello" in lettered) shouldBe true
        result.drawn shouldBe emptyList()
    }

    // Beside a caption whose sweep reaches it, over the whole of the page a draw is given, each way it comes to one
    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = ["as read", "answered as a sign", "from its record", "in a tile", "on a seam's band"])
    fun `an empty spot's pixels stay as they were wherever it is drawn`(from: String) {
        val spot = { x: Int, y: Int -> x in 100 until 178 && y in 100 until 130 && (x / 4 + y / 4) % 2 == 0 }
        val caption = { x: Int, y: Int -> x in 195 until 225 && y in 100 until 130 && (x / 4 + y / 4) % 2 == 0 }
        val core = mask { x, y -> (x in 100 until 172 || x in 195 until 225) && y in 100 until 130 }
        val gray = IntArray(width * height) {
            if (spot(it % width, it / width) || caption(it % width, it / width)) 20 else 150
        }
        fun region(left: Int, right: Int, original: String, lettering: String) =
            PageRegion(Box(left, 100, right, 130).onPage(width, height), original, lettering, letterBox = null)
        val read = listOf(
            region(100, 160, "口口口", "").copy(foundEmpty = true, drawing = from == "answered as a sign"),
            region(195, 225, "こんにちは", "Hello"),
        )
        val regions = when (from) {
            "from its record" ->
                PageRecord.decode(PageRecord.encode(PageRead(read, core), width, height), width, height)!!.regions
            "in a tile" -> StripTiles.split(Raster(width, height, IntArray(width * height) { -1 }), read, core)
                .single().regions
            "on a seam's band" -> read.map {
                Seams.onBand(Seams.onPage(it, height, 115, 1600, above = true), height, 115, 1600, above = true)
            }
            else -> read
        }

        val erased = PageErase(gray, core, width, height, raw = true) { _, _ -> shape { _, _ -> false } }.run(
            regions.map {
                val leftOut = PagePipeline.isLeftOut(it, RegionKind.entries.toSet(), emptyList(), width, height)
                PagePipeline.eraseRegion(it, leftOut)
            },
        )

        val filled = IntArray(gray.size) { if (erased.erase[it]) 255 else gray[it] }
        fun box(
            pixels: IntArray,
        ) = (100 until 130).map { y -> pixels.toList().subList(y * width + 100, y * width + 178) }
        box(filled) shouldBe box(gray)
        count { x, y -> caption(x, y) && !erased.erase[y * width + x] } shouldBe 0
        erased.letters.map { it.lettering } shouldBe listOf("Hello")
        erased.drawn shouldBe emptyList()
    }

    // As drawn lettering it would take the bubble inside it along, whose English was paid for
    @Test
    fun `an answered line inside an empty spot read as a sign is still lettered`() {
        val spot = PageRegion(PageBox(0.1f, 0.2f, 0.9f, 0.8f), "口口口", "", null, drawing = true, foundEmpty = true)
        val gray = IntArray(width * height) { if (text(it % width, it / width)) 20 else 150 }

        val erased = PageErase(gray, core, width, height, raw = true) { _, _ -> shape { _, _ -> false } }.run(
            listOf(
                PagePipeline.eraseRegion(spot, leftOut = true),
                EraseRegion(Box(450, 440, 550, 560), "こんにちは", "Hello"),
            ),
        )

        erased.letters.map { it.lettering } shouldBe listOf("Hello")
    }

    // The model's box holds a second line apart from the caption's own, erased with it
    @Test
    fun `text left unread in a box twice as wide brings back nothing inside an answered one's`() {
        val text = { x: Int, y: Int -> x in 185 until 215 && (y in 100 until 130 || y in 188 until 202) }
        val gray = IntArray(width * height) {
            val (x, y) = it % width to it / width
            if (text(x, y) && (x / 4 + y / 4) % 2 == 0) 20 else 150
        }
        fun erased(vararg unread: EraseRegion): Int {
            val erase = PageErase(gray, mask(text), width, height, raw = true) { _, _ -> shape { _, _ -> false } }
            val result = erase.run(listOf(EraseRegion(Box(450, 237, 675, 500), "こんにちは", "Hello"), *unread))
            return count { x, y -> x in 180 until 270 && y in 95 until 200 && result.erase[y * width + x] }
        }

        erased(EraseRegion(Box(450, 237, 920, 500), "", "", leftOut = true, unread = true)) shouldBe erased()
        val spot = PageRegion(PageBox(0.45f, 0.237f, 0.92f, 0.5f), "口口口", "", letterBox = null, foundEmpty = true)
        erased(PagePipeline.eraseRegion(spot, leftOut = true)) shouldBe erased()
    }

    @Test
    fun `a bubble inside a kind left as drawn is still cleaned and lettered, the kind keeping only its own pixels`() {
        // A sound effect's box running wide round its strokes and round a speech line well apart from them
        val sfx = { x: Int, y: Int -> x in 60 until 120 && y in 100 until 130 && (x / 4 + y / 4) % 2 == 0 }
        val speech = { x: Int, y: Int -> x in 200 until 230 && y in 100 until 130 && (x / 4 + y / 4) % 2 == 0 }
        val core = mask { x, y -> (x in 60 until 120 || x in 200 until 230) && y in 100 until 130 }
        val gray = IntArray(width * height) {
            if (sfx(it % width, it / width) || speech(it % width, it / width)) 20 else 150
        }
        val erase = PageErase(gray, core, width, height, raw = true) { _, _ -> shape { _, _ -> false } }

        val result = erase.run(
            listOf(
                EraseRegion(Box(125, 225, 625, 350), "ドドド", "Rumble", leftOut = true),
                EraseRegion(Box(475, 235, 600, 340), "こんにちは", "Hello"),
            ),
        )

        val sfxErased = count { x, y -> sfx(x, y) && result.erase[y * width + x] }
        val speechLeft = count { x, y -> speech(x, y) && !result.erase[y * width + x] }
        val lettered = result.letters.map { it.lettering }.toSet()
        sfxErased shouldBe 0
        speechLeft shouldBe 0
        ("Hello" in lettered) shouldBe true
        ("Rumble" in lettered) shouldBe false
    }

    @Test
    fun `a bubble read again as a kind left out brings back none of the speech's strokes past its shrunk box`() {
        // One 50 px line in a bubble, its strokes 15 px past the detector's core on every side. The model's loose box
        // shrinks to the text grown 12 px (163 to 236), while the text's own reach is 0.35 of its short side, 17 px
        // (158 to 242): the strokes in that 3 to 4 px ring outside the shrunk box are the speech's, not the kind's
        val strokes = { x: Int, y: Int -> x in 160 until 240 && y in 160 until 240 && (x / 4 + y / 4) % 2 == 0 }
        val core = mask { x, y -> x in 175 until 225 && y in 175 until 225 }
        val gray = IntArray(width * height) {
            if (ring(it % width, it / width) || strokes(it % width, it / width)) 20 else 245
        }
        val erase = PageErase(gray, core, width, height, raw = false) { _, _ -> shape(::disk) }

        val result = erase.run(
            listOf(
                EraseRegion(Box(300, 300, 700, 700), "こんにちは", "Hello"),
                EraseRegion(Box(300, 300, 700, 700), "ゴゴゴ", "Rumble", leftOut = true),
            ),
        )

        val strokesLeft = count { x, y -> strokes(x, y) && !result.erase[y * width + x] }
        val lettered = result.letters.map { it.lettering }.toSet()
        strokesLeft shouldBe 0
        ("Hello" in lettered) shouldBe true
        ("Rumble" in lettered) shouldBe false
        result.drawn shouldBe emptyList()
    }

    @ParameterizedTest(name = "an outline between the pieces: {0}")
    @CsvSource("false, true", "true, false")
    fun `a raw column's next piece its block rule dropped is erased with it, unless an outline divides them`(
        outlined: Boolean,
        erased: Boolean,
    ) {
        // A column read as a larger piece 30 px thick and a smaller one 40 px thick 50 px below: thin lines elsewhere
        // hold the page's glyph to 6 px, so the block rule takes them for two blocks, keeps the larger, and the
        // model's loose box shrinks to it, past its own text's reach (a line and a half of its 30 px)
        val upper = { x: Int, y: Int -> x in 200 until 230 && y in 80 until 150 }
        val lower = { x: Int, y: Int -> x in 195 until 235 && y in 200 until 245 }
        val thin = { x: Int, y: Int ->
            y in 340 until 346 &&
                (x in 20 until 120 || x in 140 until 240 || x in 260 until 360)
        }
        // An outline crossing the way between the pieces
        val outline = { x: Int, y: Int -> outlined && y in 172 until 178 && x in 205 until 225 }
        val core = mask { x, y -> upper(x, y) || lower(x, y) || thin(x, y) }
        val gray = IntArray(width * height) {
            val x = it % width
            val y = it / width
            if (((upper(x, y) || lower(x, y)) && x % 10 < 7 && y % 10 < 7) || thin(x, y) || outline(x, y)) 20 else 230
        }
        val erase = PageErase(gray, core, width, height, raw = true) { _, _ -> shape { _, _ -> false } }

        val result = erase.run(listOf(EraseRegion(Box(375, 150, 700, 650), "キャあ", "Yaaah!")))

        val left = count { x, y -> lower(x, y) && gray[y * width + x] < 128 && !result.erase[y * width + x] }
        (left == 0) shouldBe erased
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(
        delimiter = '|',
        textBlock = """
        dark lines on mid-tone art: strokes go | 20  | false | 150 | true  | false | false | false | true | false
        light fill, dark outline: strokes go   | 230 | true  | 150 | true  | false | false | false | true | false
        mid-grey lines: hull goes              | 120 | false | 150 | true  | false | true  | false | true | true
        grey fill, dark outline, white: hull   | 120 | true  | 250 | true  | false | true  | false | true | true
        a slanted and an upright line: box     | 20  | false | 150 | false | false | true  | true  | true | true
        a close-up's box: box goes             | 20  | false | 150 | true  | true  | true  | true  | true | true""",
    )
    fun `a slanted caption erases its lines' strokes or hull, not the art in its upright box's corners`(
        case: String,
        ink: Int,
        outlined: Boolean,
        art: Int,
        bothSlanted: Boolean,
        lettered: Boolean,
        betweenErased: Boolean,
        cornerErased: Boolean,
        fringeErased: Boolean,
        farErased: Boolean,
    ) {
        // Two lines of text inside a caption's box, bands 11 rows tall climbing 60 over 120, 50 px apart, past each
        // line's own growth; or the second one upright. Outlined lettering is filled inside a dark outline; a mid-grey
        // anti-aliased fringe runs a pixel above the first band. The art between the bands is inside their hull, the
        // box's top left corner far above them
        fun d(x: Int, y: Int) = y - (275 - (x - 110) / 2)
        val first = { x: Int, y: Int -> x in 110 until 230 && abs(d(x, y)) < 6 }
        val fringe = { x: Int, y: Int -> x in 110 until 230 && d(x, y) == -6 }
        val second = { x: Int, y: Int ->
            x in 110 until 230 && if (bothSlanted) abs(y - (325 - (x - 110) / 2)) < 6 else y in 300 until 313
        }
        val core = mask { x, y -> first(x, y) || second(x, y) }
        val gray = IntArray(width * height) {
            val x = it % width
            val y = it / width
            when {
                first(x, y) || second(x, y) -> if (outlined && abs(d(x, y)) >= 4 && first(x, y)) 20 else ink
                fringe(x, y) -> 120
                else -> art
            }
        }
        val box = Box(250, 500, 600, 825)
        val erase = PageErase(gray, core, width, height, raw = false) { _, _ -> shape { _, _ -> false } }

        val result = erase.run(
            listOf(EraseRegion(box, "分秒必爭", "Every second", letterBox = if (lettered) box else null)),
        )

        fun erased(test: (Int, Int) -> Boolean) = count { x, y -> test(x, y) && result.erase[y * width + x] } > 0
        // Halfway between the bands, along their slant; a pixel above the first band, and three, which the stepped
        // band's next column already reaches diagonally at two
        val between = erased { x, y -> x in 150 until 190 && abs(y - (300 - (x - 110) / 2)) < 2 }
        val corner = erased { x, y -> x in 102 until 120 && y in 204 until 214 }
        val fringeHit = erased { x, y -> x in 150 until 190 && d(x, y) == -6 }
        val far = erased { x, y -> x in 150 until 190 && d(x, y) == -8 }
        // And all of the first band's own lettering, fill and outline alike
        val left = count { x, y -> first(x, y) && !result.erase[y * width + x] }
        assertSoftly {
            withClue("between the bands") { between shouldBe betweenErased }
            withClue("the box's corner") { corner shouldBe cornerErased }
            withClue("a pixel above the band") { fringeHit shouldBe fringeErased }
            withClue("three pixels above the band") { far shouldBe farErased }
            withClue("the band's lettering left") { left shouldBe 0 }
        }
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(
        delimiter = '|',
        textBlock = """
        a slanted line grows by its band, not its tall box | true  | 19
        a straight line grows by its box's short side      | false | 31""",
    )
    fun `a caption's line is grown by its strokes' thickness, so a slanted one takes no art round it`(
        case: String,
        slanted: Boolean,
        rows: Int,
    ) {
        // A line of text on mid-grey art running on past its caption's box: a band 7 rows tall climbing 100 over 200,
        // or one 13 thick. Past the box's own padding, only the line's growth is erased
        val line = { x: Int, y: Int ->
            x in 100 until 300 && if (slanted) abs(y - (300 - (x - 100) / 2)) < 4 else y in 200 until 213
        }
        val core = mask { x, y -> line(x, y) }
        // Mid-grey lettering, so a slanted caption erases its hull rather than its strokes alone
        val gray = IntArray(width * height) { if (line(it % width, it / width)) 120 else 150 }
        val box = if (slanted) Box(250, 565, 600, 760) else Box(250, 500, 600, 532)
        val erase = PageErase(gray, core, width, height, raw = false) { _, _ -> shape { _, _ -> false } }

        val result = erase.run(listOf(EraseRegion(box, "急げ", "Hurry")))

        val erasedAt280 = (0 until height).count { result.erase[it * width + 280] }
        erasedAt280 shouldBe rows
    }

    // The line above: a slanted one's box is as tall as its slant, so its English is sized at most to the original's
    // characters' pitch along it (its box's diagonal, 226 px, over them); a straight one by its box's short side (13 px)
    @ParameterizedTest(name = "slanted {0}, {1}, whole {2}: {3}")
    @CsvSource(
        // One character: its pitch (226 px) is past what its box says (1.3 by the box's 106 px short side)
        "true, 急, false, 137.8",
        "true, 急いで行け, false, 45.27",
        // A box read round all of its text: the detector found only part of it, so its lines carry fewer characters
        "true, 急いで行け, true, 137.8",
        "false, 急いで行け, false, 16.9",
    )
    fun `a slanted caption is lettered at its characters' pitch, never larger than its box says`(
        slanted: Boolean,
        original: String,
        whole: Boolean,
        glyph: Double,
    ) {
        val line = { x: Int, y: Int ->
            x in 100 until 300 && if (slanted) abs(y - (300 - (x - 100) / 2)) < 4 else y in 200 until 213
        }
        val gray = IntArray(width * height) { if (line(it % width, it / width)) 120 else 150 }
        val box = if (slanted) Box(250, 565, 600, 760) else Box(250, 500, 600, 532)
        val erase = PageErase(gray, mask { x, y -> line(x, y) }, width, height, raw = false) { _, _ ->
            shape { _, _ -> false }
        }

        val result = erase.run(listOf(EraseRegion(box, original, "Hurry", whole = whole)))

        result.letters.single().glyph shouldBe (glyph plusOrMinus 0.01)
    }
}
