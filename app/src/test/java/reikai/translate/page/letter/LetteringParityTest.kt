package reikai.translate.page.letter

import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.shouldBe
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import reikai.translate.page.erase.spikeLetter
import reikai.translate.page.image.Raster
import java.io.File
import javax.imageio.ImageIO

/**
 * The lettering's layout against the spike's own, page by page, on what `spikescripts/letter_record.py` recorded in
 * Comic Neue Bold: every width the spike measured is replayed, so each size, line break and place must come out the
 * same. CI replays the public pages `scripts/ci/fetch-test-pages.sh` fetches; set RK_ERASE_PARITY to a recorded
 * folder to run this, or it is skipped.
 */
class LetteringParityTest {

    private val root = System.getenv("RK_ERASE_PARITY")?.let(::File)

    @Test
    fun `each recorded page is lettered as the spike lettered it`() {
        assumeTrue(root?.isDirectory == true, "RK_ERASE_PARITY is not a recorded folder")
        val report = root!!.listFiles()!!.filter {
            File(it, "lettering.json").exists()
        }.sortedBy { it.name }.map(::compare)
        report.forEach(::println)

        // A folder holding no recorded page would otherwise pass, comparing nothing
        report.shouldNotBeEmpty()

        report.filter { !it.endsWith(" same") } shouldBe emptyList()
    }

    private fun compare(page: File): String {
        val record = Json.parseToJsonElement(File(page, "lettering.json").readText()) as JsonObject
        val widths = record.getValue("widths").jsonObject
        val measure = Measure { text, size ->
            widths[size.toString()]?.jsonObject?.get(text)?.jsonPrimitive?.double
                ?: error("measured \"$text\" at $size, which the spike never measured")
        }
        val letters = (Json.parseToJsonElement(File(page, "p.letters.json").readText()) as JsonArray).map {
            spikeLetter(it.jsonObject)
        }
        val labelImage = ImageIO.read(File(page, "labels.png")).raster
        val width = labelImage.width
        val labels = IntArray(width * labelImage.height) { labelImage.getSample(it % width, it / width, 0) }
        val lines = try {
            Lettering(
                measure,
            ).lay(letters, labels, BooleanArray(labels.size), gray(File(page, "p.lama.png")), width, labelImage.height)
        } catch (e: IllegalStateException) {
            return "${page.name}: ${e.message}"
        }
        val ours = lines.map {
            listOf(it.text, it.mid - measure.width(it.text, it.size) / 2, it.top, it.size, it.outline, it.light)
        }
        val theirs = record.getValue("drawn").jsonArray.map { it.jsonObject }.map {
            listOf(
                it.getValue("text").jsonPrimitive.content,
                it.getValue("x").jsonPrimitive.double,
                it.getValue("top").jsonPrimitive.double,
                it.getValue("size").jsonPrimitive.int,
                it.getValue("stroke").jsonPrimitive.int,
                // Recorded before the ink was: black throughout
                it["fill"]?.jsonPrimitive?.content == "white",
            )
        }
        val firstApart = ours.indices.firstOrNull { it >= theirs.size || ours[it] != theirs[it] }
        return "${page.name}: ${ours.size} lines, spike ${theirs.size}" +
            if (firstApart == null && ours.size == theirs.size) {
                " same"
            } else {
                "; first apart: ${ours.getOrNull(
                    firstApart ?: theirs.size,
                )} against ${theirs.getOrNull(firstApart ?: ours.size)}"
            }
    }

    /** The filled page's grey levels, as the lettering sees them. */
    private fun gray(file: File): IntArray {
        val image = ImageIO.read(file)
        val argb = image.getRGB(0, 0, image.width, image.height, null, 0, image.width)
        return Raster(image.width, image.height, argb).gray()
    }
}
