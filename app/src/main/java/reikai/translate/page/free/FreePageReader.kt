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
    private val ocr: MangaOcr,
    private val sessions: List<OrtSession>,
) : PageReading {

    // ONNX Runtime frees a closed session's memory at once, so a close must never overlap a read still running
    private val lock = Any()
    private var closed = false

    override fun close() = synchronized(lock) {
        closed = true
        sessions.forEach(OrtSession::close)
    }

    /**
     * The page's regions and the detector's [Detection.core], which the erase reads to find lettering; read one page
     * at a time, and a cancelled caller stops at the next crop.
     */
    override suspend fun read(page: Raster): PageRead {
        val context = currentCoroutineContext()
        val w = page.width
        val h = page.height
        val gray = page.gray()
        return synchronized(lock) {
            check(!closed) { "The page models were closed" }
            val found = detector.detect(page)
            val regions = TextBlocks.of(gray, found.lines, w, h).mapNotNull { block ->
                region(block, gray, w, h, context)
            }
            PageRead(regions, found.core)
        }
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
        /** The reader over the model files [fileOf] gives, about 120 MB held until it is closed. */
        fun open(fileOf: (PageModel) -> File): FreePageReader = Onnx.opening { open, opened ->
            FreePageReader(TextDetector(open(fileOf(PageModel.TEXT_DETECTOR))), MangaOcr.open(open, fileOf), opened)
        }
    }
}
