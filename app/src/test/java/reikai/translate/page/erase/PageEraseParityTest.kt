package reikai.translate.page.erase

import io.kotest.matchers.shouldBe
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import reikai.translate.page.image.Box
import java.io.File
import javax.imageio.ImageIO

/**
 * The erase against the spike's own, page by page, on what `spikescripts/seg_record.py` recorded: the same grey page,
 * detector mask and regions, with every SAM answer replayed. The pages are copyrighted, so they stay on the machine
 * that recorded them: set RK_ERASE_PARITY to that folder to run this; without it the test is skipped.
 */
class PageEraseParityTest {

    private val root = System.getenv("RK_ERASE_PARITY")?.let(::File)

    @Test
    fun `each recorded page erases what the spike erased`() {
        assumeTrue(root?.isDirectory == true, "RK_ERASE_PARITY is not a recorded folder")
        val report = root!!.listFiles()!!.filter { File(it, "gray.png").exists() }.sortedBy { it.name }.map(::compare)
        report.forEach(::println)

        report.filter { !it.endsWith(" same") } shouldBe emptyList()
    }

    private fun compare(page: File): String {
        val grayImage = ImageIO.read(File(page, "gray.png"))
        val width = grayImage.width
        val height = grayImage.height
        val gray = IntArray(width * height) { grayImage.raster.getSample(it % width, it / width, 0) }
        val core = mask(File(page, "core.png"))
        val queries = (Json.parseToJsonElement(File(page, "queries.json").readText()) as JsonArray).map {
            it.jsonObject
        }
        var asked = 0
        val sam = Segmenter { box, point ->
            val q = queries.getOrNull(asked++) ?: error("SAM asked $asked times, recorded ${queries.size}")
            val want = q.getValue("box").jsonArray.map { it.jsonPrimitive.int }
            val wantPoint = (q["point"] as? JsonArray)?.map { it.jsonPrimitive.int }
            val got = listOf(box.left, box.top, box.right, box.bottom)
            check(wantPoint == point?.let { listOf(it.x, it.y) } && (point != null || want == got)) {
                "SAM asked ${got}${point?.let {
                    " at $it"
                }.orEmpty()}, recorded $want${wantPoint?.let { " at $it" }.orEmpty()}"
            }
            mask(File(page, q.getValue("mask").jsonPrimitive.content))
        }
        val regions = (Json.parseToJsonElement(File(page, "regions.json").readText()) as JsonArray).map {
            region(it.jsonObject)
        }
        val result = try {
            PageErase(gray, core, width, height, raw = page.name.startsWith("raw_"), sam = sam).run(regions)
        } catch (e: IllegalStateException) {
            return "${page.name}: ${e.message}"
        }
        val erase = mask(File(page, "p.erase.png"))
        val lines = mask(File(page, "p.lines.png"))
        val labels = ImageIO.read(File(page, "labels.png")).raster
        val differ = erase.indices.count { erase[it] != result.erase[it] }
        val linesDiffer = lines.indices.count { lines[it] != result.keptLines[it] }
        val labelsDiffer = result.labels.indices.count {
            result.labels[it] !=
                labels.getSample(it % width, it / width, 0)
        }
        val letters = (Json.parseToJsonElement(File(page, "p.letters.json").readText()) as JsonArray).map {
            letter(it.jsonObject)
        }
        val ours = result.letters.map(::rounded)
        val same = differ == 0 && linesDiffer == 0 && labelsDiffer == 0 && letters == ours && asked == queries.size
        val lettersSaid = if (letters == ours) "match" else "differ: $ours against $letters"
        return "${page.name}: erase ${erase.count { it }} px, $differ differ; kept lines $linesDiffer differ; " +
            "labels $labelsDiffer differ; letters $lettersSaid; SAM $asked of ${queries.size}" +
            if (same) " same" else ""
    }

    /** A letter from the spike's JSON, its real values rounded so the two languages' last digits cannot differ. */
    private fun letter(o: JsonObject) = Letter(
        lettering = o.getValue("english").jsonPrimitive.content,
        textBox = boxOf(o.getValue("text_box")),
        centreX = r6(o.getValue("centre").jsonArray[0].jsonPrimitive.double),
        centreY = r6(o.getValue("centre").jsonArray[1].jsonPrimitive.double),
        bubble = o.getValue("bubble").jsonPrimitive.int,
        lobe = o["lobe"]?.jsonPrimitive?.int ?: 0,
        glyph = r6(o.getValue("glyph").jsonPrimitive.double),
        ownSize = o["own_size"]?.jsonPrimitive?.boolean == true,
    )

    private fun rounded(l: Letter) = l.copy(centreX = r6(l.centreX), centreY = r6(l.centreY), glyph = r6(l.glyph))

    private fun r6(v: Double) = Math.round(v * 1e6) / 1e6

    private fun region(o: JsonObject) = EraseRegion(
        box = boxOf(o.getValue("box")),
        original = o["text"]?.jsonPrimitive?.content.orEmpty(),
        lettering = o["english"]?.jsonPrimitive?.content.orEmpty(),
        letterBox = (o["letter_box"] as? JsonArray)?.let(::boxOf),
        lettered = o["lettered"]?.jsonPrimitive?.boolean == true,
    )

    private fun boxOf(e: kotlinx.serialization.json.JsonElement) =
        e.jsonArray.map { it.jsonPrimitive.int }.let { Box(it[0], it[1], it[2], it[3]) }

    private fun mask(file: File): BooleanArray {
        val raster = ImageIO.read(file).raster
        return BooleanArray(raster.width * raster.height) {
            raster.getSample(it % raster.width, it / raster.width, 0) >
                0
        }
    }
}
