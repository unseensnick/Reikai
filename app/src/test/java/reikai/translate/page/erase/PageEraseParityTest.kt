package reikai.translate.page.erase

import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.shouldBe
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import reikai.translate.page.image.Box
import reikai.translate.page.image.Mask
import java.io.File
import javax.imageio.ImageIO

/**
 * The erase against the spike's own, page by page, on what `spikescripts/seg_record.py` recorded: the same grey page,
 * detector mask and regions, with every SAM answer replayed. CI replays the public pages
 * `scripts/ci/fetch-test-pages.sh` fetches; set RK_ERASE_PARITY to a recorded folder to run this, or it is skipped.
 */
class PageEraseParityTest {

    private val root = System.getenv("RK_ERASE_PARITY")?.let(::File)

    @Test
    fun `each recorded page erases what the spike erased`() {
        assumeTrue(root?.isDirectory == true, "RK_ERASE_PARITY is not a recorded folder")
        val report = root!!.listFiles()!!.filter { File(it, "gray.png").exists() }.sortedBy { it.name }.map(::compare)
        report.forEach(::println)

        // A folder holding no recorded page would otherwise pass, comparing nothing
        report.shouldNotBeEmpty()

        report.filter { !it.endsWith(" same") } shouldBe emptyList()
    }

    // One box answered twice, once with nothing: the erased original must not come back beside the English
    @Test
    fun `text left unread on a lettered region's own box brings nothing it erased back`() {
        assumeTrue(root?.isDirectory == true, "RK_ERASE_PARITY is not a recorded folder")
        val pages = root!!.listFiles()!!.filter { File(it, "gray.png").exists() }.sortedBy { it.name }

        val back = pages.map { page ->
            val recorded = Recorded(page)
            val unread = recorded.regions.filter { it.lettering.isNotBlank() && !it.drawing }
                .map { EraseRegion(it.box, "", "", leftOut = true, unread = true) }
            val alone = recorded.erased().erase
            val beside = Recorded(page).let { it.erased(it.regions + unread) }.erase
            page.name to alone.indices.count { alone[it] && !beside[it] }
        }

        back.shouldNotBeEmpty()
        back.filter { it.second > 0 } shouldBe emptyList()
    }

    // The public Korean page whose two joined bubbles the bubble detector shapes apart, as the phone read it: the upper
    // line's glyph feet run past its detected line into the lower bubble, which took them for the line they share
    @Test
    fun `a glyph's foot in the joined bubble below is erased with its text`() {
        val page = root?.let { File(it, "raw_ko_meomil_p1") }
        assumeTrue(page?.isDirectory == true, "RK_ERASE_PARITY holds no raw_ko_meomil_p1")
        val grayImage = ImageIO.read(File(page, "gray.png"))
        val width = grayImage.width
        val height = grayImage.height
        val gray = IntArray(width * height) { grayImage.raster.getSample(it % width, it / width, 0) }
        val core = mask(File(page!!, "core.png"))
        val bubbles = listOf(
            Box(525, 358, 894, 514),
            Box(301, 92, 709, 350),
            Box(847, 535, 1072, 773),
            Box(487, 1038, 896, 1243),
            Box(465, 1236, 951, 1447),
            Box(469, 1037, 952, 1444),
        )
        val regions = listOf(
            EraseRegion(Box(508, 777, 769, 842), "형 오토바이 좀 바꿈 안돼요??", "Hyung, can you fix your motorcycle a bit??"),
            EraseRegion(Box(492, 891, 827, 950), "보는 제가 다 힘들어요 ㅋㅋ", "Watching you tires me out, haha."),
        )

        val result = PageErase(
            gray,
            core,
            width,
            height,
            raw = true,
            shapes = BubbleShapes(gray, core, width, height, bubbles, emptyList()),
        )
            .run(regions)

        // The upper line's ink, 1195..1240 down and 540..850 across, all erased
        val left = (1195 until 1240).sumOf { y ->
            (540 until 850).count { x ->
                gray[y * width + x] < 100 &&
                    !result.erase[y * width + x]
            }
        }
        // The outline where the two bubbles meet, at the left notch 500..530 x 1236..1260, stays whole
        val outline = (1236 until 1260).sumOf { y -> (500 until 530).count { x -> gray[y * width + x] < 100 } }
        val kept = (1236 until 1260).sumOf { y ->
            (500 until 530).count { x -> gray[y * width + x] < 100 && !result.erase[y * width + x] }
        }
        left shouldBe 0
        kept shouldBe outline
    }

    // The same page's brush title 딸랑~ on open paper above a bubble, as the phone read it: the shape stops at its
    // first stroke, which ran on past it as an "i" with a speck above it
    @Test
    fun `a brush title's stroke the bubble's edge runs through is erased with it`() {
        val page = root?.let { File(it, "raw_ko_meomil_p1") }
        assumeTrue(page?.isDirectory == true, "RK_ERASE_PARITY holds no raw_ko_meomil_p1")
        val grayImage = ImageIO.read(File(page, "gray.png"))
        val width = grayImage.width
        val height = grayImage.height
        val gray = IntArray(width * height) { grayImage.raster.getSample(it % width, it / width, 0) }
        val core = mask(File(page!!, "core.png"))
        val bubbles = listOf(Box(301, 92, 709, 350))
        val regions = listOf(EraseRegion(Box(242, 25, 488, 84), "딸랑~", "Jingle~"))

        val result = PageErase(
            gray,
            core,
            width,
            height,
            raw = true,
            shapes = BubbleShapes(gray, core, width, height, bubbles, emptyList()),
        )
            .run(regions)

        // The title's first stroke and the speck, 230..262 across and 15..100 down
        val left = (15 until 100).sumOf { y ->
            (230 until 262).count { x -> gray[y * width + x] < 100 && !result.erase[y * width + x] }
        }
        left shouldBe 0
    }

    // A recorded page, its shapes replayed in the order they were asked
    private inner class Recorded(private val page: File) {
        private val grayImage = ImageIO.read(File(page, "gray.png"))
        val width = grayImage.width
        val height = grayImage.height
        private val gray = IntArray(width * height) { grayImage.raster.getSample(it % width, it / width, 0) }
        private val core = mask(File(page, "core.png"))
        val queries = (Json.parseToJsonElement(File(page, "queries.json").readText()) as JsonArray).map {
            it.jsonObject
        }
        var asked = 0
        private val sam = Segmenter { box, point ->
            val q = queries.getOrNull(asked++) ?: error("SAM asked $asked times, recorded ${queries.size}")
            val want = q.getValue("box").jsonArray.map { it.jsonPrimitive.int }
            val wantPoint = (q["point"] as? JsonArray)?.map { it.jsonPrimitive.int }
            val got = listOf(box.left, box.top, box.right, box.bottom)
            check(wantPoint == point?.let { listOf(it.x, it.y) } && (point != null || want == got)) {
                "SAM asked ${got}${point?.let {
                    " at $it"
                }.orEmpty()}, recorded $want${wantPoint?.let { " at $it" }.orEmpty()}"
            }
            Mask.page(width, height, mask(File(page, q.getValue("mask").jsonPrimitive.content)))
        }
        val regions = (Json.parseToJsonElement(File(page, "regions.json").readText()) as JsonArray).map {
            region(it.jsonObject)
        }

        fun erased(of: List<EraseRegion> = regions) =
            PageErase(gray, core, width, height, raw = page.name.startsWith("raw_"), shapes = sam).run(of)
    }

    private fun compare(page: File): String {
        val recorded = Recorded(page)
        val width = recorded.width
        val result = try {
            recorded.erased()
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
            rounded(spikeLetter(it.jsonObject))
        }
        val ours = result.letters.map(::rounded)
        val (asked, queries) = recorded.asked to recorded.queries
        val same = differ == 0 && linesDiffer == 0 && labelsDiffer == 0 && letters == ours && asked == queries.size
        val lettersSaid = if (letters == ours) "match" else "differ: $ours against $letters"
        return "${page.name}: erase ${erase.count { it }} px, $differ differ; kept lines $linesDiffer differ; " +
            "labels $labelsDiffer differ; letters $lettersSaid; SAM $asked of ${queries.size}" +
            if (same) " same" else ""
    }

    // The spike recorded no region a letter came from
    private fun rounded(l: Letter) =
        l.copy(centreX = r6(l.centreX), centreY = r6(l.centreY), glyph = r6(l.glyph), from = emptyList())

    private fun r6(v: Double) = Math.round(v * 1e6) / 1e6

    private fun region(o: JsonObject) = EraseRegion(
        box = spikeBox(o.getValue("box")),
        original = o["text"]?.jsonPrimitive?.content.orEmpty(),
        lettering = o["english"]?.jsonPrimitive?.content.orEmpty(),
        letterBox = (o["letter_box"] as? JsonArray)?.let(::spikeBox),
        drawing = o["drawing"]?.jsonPrimitive?.boolean == true,
    )

    private fun mask(file: File): BooleanArray {
        val raster = ImageIO.read(file).raster
        return BooleanArray(raster.width * raster.height) {
            raster.getSample(it % raster.width, it / raster.width, 0) >
                0
        }
    }
}
