package reikai.translate.page.erase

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
    private val shapes = BubbleShapes(gray, width, 200, listOf(Box(52, 42, 148, 138)))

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

        // The paper past the detector's box, a stroke of lettering, the outline, the caption's paper; never the art
        val art = listOf(shape[160, 90], shape[60, 175], shape[250, 175])
        (listOf(shape[51, 90], shape[85, 90], shape[49, 90], shape[240, 50]) to art) shouldBe
            (listOf(paper, lettering, outline, caption) to listOf(false, false, false))
    }
}
