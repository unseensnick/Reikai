package reikai.translate.page.free

import ai.onnxruntime.OrtSession
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import reikai.translate.page.JAPANESE_TEXT
import reikai.translate.page.PageRead
import reikai.translate.page.PageReading
import reikai.translate.page.PageRegion
import reikai.translate.page.image.Raster
import reikai.translate.page.image.TextBlock
import reikai.translate.page.image.TextBlocks
import reikai.translate.page.model.PageModel
import reikai.translate.page.onPage
import java.io.File
import kotlin.coroutines.CoroutineContext

/**
 * Reads a page's original lettering with the phone's own models, no key and no network: the detector finds the
 * lines, [TextBlocks] groups them into what is read as one, and manga-ocr reads each block's crops in order. A block
 * with no Japanese in its reading is art the detector took for text. The regions come back untranslated.
 */
internal class FreePageReader(
    private val detector: TextDetector,
    private val bubbles: BubbleDetector,
    private val ocr: MangaOcr,
) : PageReading {

    /**
     * The page's regions and the detector's [Detection.core], which the erase reads to find lettering; read one page
     * at a time, and a cancelled caller stops at the next crop.
     */
    override suspend fun read(page: Raster): PageRead {
        val context = currentCoroutineContext()
        val w = page.width
        val h = page.height
        val gray = page.gray()
        val found = detector.detect(page, bubbles.detect(page).bubbles)
        val regions = TextBlocks.of(gray, found.lines, found.bubbles, w, h).mapNotNull { block ->
            region(block, gray, w, h, context)
        }
        return PageRead(regions, found.core)
    }

    private fun region(block: TextBlock, gray: IntArray, w: Int, h: Int, context: CoroutineContext): PageRegion? {
        val text = block.crops(w, h).joinToString("") {
            context.ensureActive()
            ocr.read(gray, w, it)
        }
        if (!JAPANESE_TEXT.containsMatchIn(text)) return null
        return PageRegion(block.box.onPage(w, h), original = text, lettering = "", letterBox = null)
    }

    companion object {
        /** The reader over sessions [session] opens, about 120 MB held for the batch, and the files [fileOf] gives. */
        fun open(session: (PageModel) -> OrtSession, fileOf: (PageModel) -> File, threshold: Float) =
            FreePageReader(
                TextDetector(session(PageModel.TEXT_DETECTOR), threshold),
                BubbleDetector(session(PageModel.BUBBLE_DETECTOR)),
                MangaOcr.open(session, fileOf),
            )
    }
}
