package reikai.translate.page

import ai.onnxruntime.OrtSession
import reikai.translate.engine.ReadsImages
import reikai.translate.page.free.Onnx
import reikai.translate.page.free.OpenSessions
import reikai.translate.page.free.TextDetector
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
 * the text engine. A small local model reads a page this way far better than it finds the bubbles itself.
 */
internal class LedPageReader(
    session: OrtSession,
    private val engine: ReadsImages,
    /** Check readings, or null while it is off. */
    private val readingCheck: ReadingCheck? = null,
) : PageReading {
    private val detector = TextDetector(session)

    private val held = OpenSessions(listOf(session))

    override fun close() {
        held.close()
        readingCheck?.close()
    }

    override suspend fun read(page: Raster): PageRead {
        val w = page.width
        val h = page.height
        val gray = page.gray()
        val (found, blocks) = held.inside {
            val found = detector.detect(page)
            found to TextBlocks.of(gray, found.lines, w, h)
        }
        val image = RasterPageImage(page)
        var checked = 0
        var doubted = 0
        val regions = blocks.mapNotNull { block ->
            val text = engine.askAboutImage(crop(image, block.box).jpeg, PROMPT).trim()
            // A drawing or English the detector took for text reads as nothing, or as no Japanese
            if (!JAPANESE_TEXT.containsMatchIn(text)) return@mapNotNull null
            val read = text.replace("\n", "")
            val vote = readingCheck?.vote(page, gray, block.lines, block.box)
            if (vote != null) checked++
            val doubting = vote?.takeIf { it(read) > 0 }
            if (doubting != null) doubted++
            val again = doubting?.let { v ->
                ReadingCheck.transcribe(engine, image, block.box)?.takeIf { ReadingCheck.better(it, read, v) }
            }
            val original = again ?: read
            PageRegion(block.box.onPage(w, h), original = original, lettering = "", letterBox = null)
        }
        if (readingCheck != null) ReadingCheck.logged(checked, doubted)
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
        const val PROMPT = "Transcribe the Japanese text inside the red box of this manga crop exactly, and nothing " +
            "outside it, character by character, small kana and long vowel marks included. Reply with the text " +
            "only, or with nothing if the box holds no Japanese text (only a drawing or English)."

        // As the spike cut them: a quarter of the block's longer side and a little more, read at 768 px
        private const val PAD = 10
        private const val OUTLINE_GAP = 6
        private const val CROP_SIDE = 768

        fun open(fileOf: (PageModel) -> File, engine: ReadsImages, checks: Boolean) = LedPageReader(
            Onnx.session(fileOf(PageModel.TEXT_DETECTOR)),
            engine,
            ReadingCheck.openIf(checks, fileOf),
        )
    }
}
