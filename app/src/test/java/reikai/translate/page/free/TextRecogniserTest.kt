package reikai.translate.page.free

import io.kotest.matchers.shouldBe
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.float
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import reikai.translate.page.image.Box
import reikai.translate.page.image.Raster
import reikai.translate.page.image.TextBlock
import kotlin.math.abs

class TextRecogniserTest {

    /** The spike's input on a page drawn by `scripts/reading_vote_fixtures.py`: a row, then a column. */
    private val fixture = Json.parseToJsonElement(
        javaClass.getResource("/reading-vote/recogniser-inputs.json")!!.readText(),
    ) as JsonObject

    @Test
    fun `a line goes in as OpenCV made it, within a grey level`() {
        val page = Raster(
            fixture.getValue("width").jsonPrimitive.int,
            fixture.getValue("height").jsonPrimitive.int,
            fixture.getValue("argb").jsonArray.map { it.jsonPrimitive.long.toInt() }.toIntArray(),
        )

        val off = fixture.getValue("lines").jsonArray.map { it.jsonObject }.map { line ->
            val (l, t, r, b) = line.getValue("line").jsonArray.map { it.jsonPrimitive.int }
            val expected = line.getValue("planes").jsonArray.map { it.jsonPrimitive.float }
            val (planes, width) = TextRecogniser.input(page, Box(l, t, r, b))
            // One grey level is 2 / 255 on the -1..1 scale
            width to (planes.size == expected.size && planes.indices.all { abs(planes[it] - expected[it]) <= 0.0081f })
        }

        off shouldBe
            fixture.getValue("lines").jsonArray.map { it.jsonObject.getValue("width").jsonPrimitive.int to true }
    }

    @Test
    fun `a run of one class reads once, and the blank and the class past the characters are a gap and a space`() {
        // Steps: blank, A, A, blank, A, B, space, B
        val classes = 4
        val best = listOf(0, 1, 1, 0, 1, 2, 3, 2)
        val scores = FloatArray(best.size * classes).also { s ->
            best.forEachIndexed { t, k -> s[t * classes + k] = 1f }
        }

        TextRecogniser.decode(scores, best.size, classes, listOf("A", "B")) shouldBe "AAB B"
    }

    // Check readings votes manga-ocr's reading of a block's crops against this one's of its lines, so the two stages
    // read the lines in one order; lines of three sizes, so each line is a crop of its own
    @ParameterizedTest(name = "{0}")
    @CsvSource(
        delimiter = '|',
        textBlock = """
        columns    | 10, 0, 20, 60  | 40, 0, 56, 70  | 80, 0, 104, 90
        rows       | 0, 10, 60, 20  | 0, 40, 70, 56  | 0, 80, 90, 104
        mixed pair | 80, 0, 104, 90 | 0, 120, 90, 144 | 10, 0, 20, 60""",
    )
    fun `the recogniser reads a block's lines in the order manga-ocr reads its crops`(
        case: String,
        first: String,
        second: String,
        third: String,
    ) {
        val lines = listOf(first, second, third).map { box ->
            box.split(",").map { it.trim().toInt() }.let { (l, t, r, b) -> Box(l, t, r, b) }
        }
        val page = Raster(200, 200, IntArray(200 * 200) { -1 })
        val read = mutableListOf<Int>()
        val recogniser = TextRecogniser({ _, width ->
            read += width
            FloatArray(3) to longArrayOf(1, 1, 3)
        }, listOf("A"))

        recogniser.read(page, lines)

        val crops = TextBlock(Box.around(lines), lines).crops(page.width, page.height)
        read shouldBe
            crops.map { crop ->
                TextRecogniser.input(page, lines.single { crop.intersectionArea(it) == it.area }).second
            }
    }
}
