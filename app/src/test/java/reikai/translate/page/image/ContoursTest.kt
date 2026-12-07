package reikai.translate.page.image

import io.kotest.matchers.shouldBe
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Test

/** Outer contours against OpenCV's own on the same image (`scripts/page_image_fixtures.py`). */
class ContoursTest {

    private val fixture = Json.parseToJsonElement(
        javaClass.getResource("/page-image/contours.json")!!.readText(),
    ) as JsonObject
    private val width = fixture.getValue("width").jsonPrimitive.int
    private val height = fixture.getValue("height").jsonPrimitive.int
    private val mask = ints("mask").map { it != 0 }.toBooleanArray()

    private fun ints(key: String) = fixture.getValue(key).jsonArray.map { it.jsonPrimitive.int }

    /** Each contour as its points, area and hull area, in the order of its first point. */
    private val expected = fixture.getValue("contours").jsonArray.map { it.jsonObject }.map { c ->
        val points = c.getValue("points").jsonArray.map { p ->
            p.jsonArray.let { Point(it[0].jsonPrimitive.int, it[1].jsonPrimitive.int) }
        }
        Triple(points, c.getValue("area").jsonPrimitive.double, c.getValue("hullArea").jsonPrimitive.double)
    }.sortedWith(compareBy({ it.first[0].y }, { it.first[0].x }))

    @Test
    fun `each outer contour has OpenCV's corner points, area and hull area`() {
        val (contours, _) = Contours.outer(mask, width, height)

        contours.map { Triple(it.points, it.area, it.hullArea) } shouldBe expected
    }

    @Test
    fun `the largest contour fills as OpenCV draws it`() {
        val (contours, parts) = Contours.outer(mask, width, height)

        val filled = Contours.fill(contours.maxBy { it.area }, parts, width, height)

        filled.map { if (it) 1 else 0 } shouldBe ints("largestFilled")
    }
}
