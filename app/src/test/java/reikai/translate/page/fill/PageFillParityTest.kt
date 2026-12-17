package reikai.translate.page.fill

import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.shouldBe
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import reikai.translate.page.image.Raster
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO
import kotlin.math.abs

/**
 * The fill against the spike's own, page by page, on what `spikescripts/fill_record.py` recorded beside the erase's
 * recording: the decoded page, the erase and its bubbles, the page after each stage, and LaMa's inputs and answers,
 * which are replayed. CI replays the public pages `scripts/ci/fetch-test-pages.sh` fetches; set RK_ERASE_PARITY to a
 * recorded folder to run this, or it is skipped.
 */
class PageFillParityTest {

    private val root = System.getenv("RK_ERASE_PARITY")?.let(::File)

    @Test
    fun `each recorded page is filled as the spike filled it`() {
        assumeTrue(root?.isDirectory == true, "RK_ERASE_PARITY is not a recorded folder")
        val report = root!!.listFiles()!!.filter { File(it, "page.png").exists() }.sortedBy { it.name }.map(::compare)
        report.forEach(::println)

        // A folder holding no recorded page would otherwise pass, comparing nothing
        report.shouldNotBeEmpty()

        report.filter { !it.endsWith(" same") } shouldBe emptyList()
    }

    private fun compare(page: File): String {
        val raster = raster(File(page, "page.png"))
        val width = raster.width
        val erase = mask(File(page, "p.erase.png"))
        val labelImage = ImageIO.read(File(page, "labels.png")).raster
        val labels = IntArray(erase.size) { labelImage.getSample(it % width, it / width, 0) }
        val patches = (Json.parseToJsonElement(File(page, "patches.json").readText()) as JsonArray).map {
            it.jsonObject
        }
        var asked = 0
        val inputsDiffer = mutableListOf<String>()
        val lama = Inpainter { planes, hole, w, h ->
            val k = asked++
            val (rw, rh) = patches[k].getValue("size").jsonArray.map { it.jsonPrimitive.int }
            check(rw == w && rh == h) { "patch $k is $w x $h, recorded $rw x $rh" }
            val want = planes(File(page, "lama_${k}_in.png"))
            val imageApart = (0 until 3).maxOf { c -> want[c].indices.maxOf { abs(want[c][it] - planes[c][it]) } }
            val wantMask = mask(File(page, "lama_${k}_mask.png"))
            val maskDiffer = wantMask.indices.count { wantMask[it] != hole[it] }
            if (imageApart > LEVEL ||
                maskDiffer > 0
            ) {
                inputsDiffer += "patch $k: image $imageApart levels, mask $maskDiffer px apart"
            }
            planes(File(page, "lama_${k}_out.png"))
        }
        val work = PageFill.Work(raster, erase, labels, emptyMap())
        val gaps =
            listOf("s1" to work::bubblePaper, "s2" to work::plainHoles, "s3" to work::strips).map { (name, stage) ->
                stage()
                name to gap(work, File(page, "fill_$name.png"), File(page, "fill_${name}_erase.png"))
            } + ("final" to work.patches(lama).let { gap(work, File(page, "p.lama.png"), null) })
        val same =
            gaps.all { it.second.worst <= LEVEL && it.second.hole == 0 } && inputsDiffer.isEmpty() &&
                asked == patches.size
        return "${page.name}: ${gaps.joinToString("; ") {
            "${it.first} ${it.second}"
        }}; LaMa $asked of ${patches.size}" +
            inputsDiffer.joinToString("") { "; $it" } + if (same) " same" else ""
    }

    private companion object {
        /** A level apart is allowed: the blur's sums run in another order. */
        const val LEVEL = 1
    }

    private data class Gap(val pixels: Int, val worst: Int, val hole: Int) {
        override fun toString() = "$pixels px apart (most $worst levels), hole $hole px apart"
    }

    /** How far the work so far is from the spike's page and hole after the same stage. */
    private fun gap(work: PageFill.Work, image: File, hole: File?): Gap {
        val want = planes(image)
        var pixels = 0
        var worst = 0
        for (p in want[0].indices) {
            val gap = (0 until 3).maxOf { abs(want[it][p] - work.planes[it][p]) }
            if (gap > 0) pixels++
            worst = maxOf(worst, gap)
        }
        val holeDiffer = hole?.let { f -> mask(f).let { m -> m.indices.count { m[it] != work.hole[it] } } } ?: 0
        return Gap(pixels, worst, holeDiffer)
    }

    /** An OpenCV-written colour PNG as red, green and blue planes. */
    private fun planes(file: File): Array<IntArray> {
        val image = ImageIO.read(file)
        val argb = image.getRGB(0, 0, image.width, image.height, null, 0, image.width)
        return Array(3) { c -> IntArray(argb.size) { argb[it] shr (16 - 8 * c) and 0xFF } }
    }

    private fun raster(file: File): Raster {
        val image: BufferedImage = ImageIO.read(file)
        return Raster(image.width, image.height, image.getRGB(0, 0, image.width, image.height, null, 0, image.width))
    }

    private fun mask(file: File): BooleanArray {
        val raster = ImageIO.read(file).raster
        return BooleanArray(raster.width * raster.height) {
            raster.getSample(it % raster.width, it / raster.width, 0) >
                0
        }
    }
}
