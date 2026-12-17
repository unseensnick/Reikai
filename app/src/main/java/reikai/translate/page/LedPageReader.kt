package reikai.translate.page

import reikai.translate.engine.ReadsImages
import reikai.translate.page.free.Detection
import reikai.translate.page.image.Box
import reikai.translate.page.image.Raster
import reikai.translate.page.image.TextBlocks
import reikai.translate.page.model.PageModel
import java.io.File
import kotlin.math.max
import kotlin.math.min

/**
 * Reads pages led by the phone's text detector: its lines grouped into blocks as the free reader groups them, and each
 * block read by an engine that reads images from a crop with the block boxed in red, since the crop's margin shows
 * the neighbouring text and an unboxed crop had a model transcribe that too. The regions come back untranslated, for
 * the text engine. A small local model reads a page this way far better than it finds the bubbles itself. The
 * detector runs in its batch's step before any request, so the phone is free while the engine answers.
 */
internal class LedPageReader(
    private val phone: PhoneStep,
    private val fileOf: (PageModel) -> File,
    private val engine: ReadsImages,
    /** Check readings. */
    private val checks: Boolean,
) : DetectedReading {

    override suspend fun read(page: Raster, found: Detection): PageRead {
        val w = page.width
        val h = page.height
        val blocks = TextBlocks.of(page.gray(), found.lines, found.bubbles, w, h)
        val image = RasterPageImage(page)
        // A drawing or English the detector took for text reads as nothing, or as no original script
        val read = blocks.mapNotNull { block ->
            val text = engine.askAboutImage(crop(image, block.box).jpeg, PROMPT)
            if (MissedText.hasOriginal(text)) block to MissedText.oneLine(text) else null
        }
        // Every vote on the phone first, then the re-reads with the phone let go; a vote reads only the page
        val votes = if (!checks || read.isEmpty()) {
            null
        } else {
            phone.run { session ->
                ReadingCheck.openIf(checks, session, fileOf)?.let { check ->
                    val gray = page.gray()
                    read.map { (block, text) -> check.vote(page, gray, block.lines, block.box, text) }
                }
            }
        }
        var doubted = 0
        val regions = read.mapIndexed { i, (block, text) ->
            val doubting = votes?.get(i)?.takeIf { it(text) > 0 }
            if (doubting != null) doubted++
            val again = doubting?.let { v ->
                ReadingCheck.transcribe(engine, image, block.box)?.takeIf { ReadingCheck.better(it, text, v) }
            }
            PageRegion(block.box.onPage(w, h), original = again ?: text, lettering = "", letterBox = null)
        }
        if (votes != null) ReadingCheck.logged(votes.size, doubted)
        return PageRead(regions, found.core)
    }

    private fun crop(image: PageImage, box: Box): EncodedImage {
        val pad = box.width.coerceAtLeast(box.height) / 4 + PAD
        val outline = Box(
            max(0, box.left - OUTLINE_GAP),
            max(0, box.top - OUTLINE_GAP),
            min(image.width, box.right + OUTLINE_GAP),
            min(image.height, box.bottom + OUTLINE_GAP),
        )
        return image.part(
            max(0, box.left - pad),
            max(0, box.top - pad),
            min(image.width, box.right + pad),
            min(image.height, box.bottom + pad),
            CROP_SIDE,
            outlines = listOf(outline),
        )
    }

    companion object {
        const val PROMPT = "Transcribe the Japanese, Chinese or Korean text inside the red box of this manga crop " +
            "exactly, and nothing outside it, character by character, small kana and long vowel marks included. " +
            "Reply with the text only, or with nothing if the box holds no such text (only a drawing or English)."

        // As the spike cut them: a quarter of the block's longer side and a little more, read at 768 px
        private const val PAD = 10
        private const val OUTLINE_GAP = 6
        private const val CROP_SIDE = 768
    }
}
