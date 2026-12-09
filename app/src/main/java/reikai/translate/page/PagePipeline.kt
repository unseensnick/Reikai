package reikai.translate.page

import ai.onnxruntime.OrtSession
import android.graphics.Bitmap
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import reikai.translate.Stopped
import reikai.translate.page.erase.EraseRegion
import reikai.translate.page.erase.Erased
import reikai.translate.page.erase.PageErase
import reikai.translate.page.erase.Segmenter
import reikai.translate.page.fill.PageFill
import reikai.translate.page.free.Lama
import reikai.translate.page.free.Onnx
import reikai.translate.page.free.Sam
import reikai.translate.page.image.Box
import reikai.translate.page.image.Raster
import reikai.translate.page.letter.LetterPainter
import reikai.translate.page.letter.Lettering
import reikai.translate.page.model.PageModel
import java.io.File

/**
 * Turns a chapter's raw pages into lettered ones: each page read by what [open] gives, its text translated, erased,
 * filled and lettered again with the phone's own models. Pages go a few at a time and each model is opened for them
 * and closed before the next, since two of them together outgrow a small phone's memory.
 */
internal class PagePipeline(
    private val fileOf: (PageModel) -> File,
    private val painter: LetterPainter,
    private val open: () -> PageReading,
    /** Whether the pages are in their original language, rather than a scanlation lettered over it. */
    private val raw: Boolean = true,
) {

    /**
     * Runs pages 0 until [count]: [page] decodes one, [translate] gives its regions their English, and [done] takes
     * each finished page, null for one left as it was (no text, or none the engine translated). Throws [Stopped] at
     * the next model once nobody is [wanted] any more, so a stopped chapter stops costing the phone too.
     */
    suspend fun run(
        wanted: () -> Boolean,
        count: Int,
        page: suspend (Int) -> Raster,
        translate: suspend (Int, List<PageRegion>) -> List<PageRegion>,
        done: suspend (Int, Bitmap?) -> Unit,
    ) {
        for (from in 0 until count step BATCH) {
            val batch = from until minOf(count, from + BATCH)
            if (!wanted()) throw Stopped()
            val read = open().use { reader ->
                batch.map { i -> page(i).let { raster -> Triple(i, raster, reader.read(raster)) } }
            }
            val work = read.map { (i, raster, found) -> Work(i, raster, translate(i, found.regions), found.core) }
            val pending = work.filter { w -> w.regions.any { it.lettering.isNotBlank() } }
            work.filter { it !in pending }.forEach { done(it.index, null) }
            if (pending.isEmpty()) continue
            if (!wanted()) throw Stopped()
            val erased = erase(pending)
            if (!wanted()) throw Stopped()
            val filled = fill(pending, erased)
            for (w in pending) {
                currentCoroutineContext().ensureActive()
                val raster = filled.getValue(w)
                val marks = erased.getValue(w)
                val lines = Lettering(
                    painter,
                ).lay(marks.letters, marks.labels, raster.gray(), raster.width, raster.height)
                val bitmap = Bitmap.createBitmap(raster.argb, raster.width, raster.height, Bitmap.Config.ARGB_8888)
                    .copy(Bitmap.Config.ARGB_8888, true)
                painter.draw(bitmap, lines.lines)
                done(w.index, bitmap)
            }
        }
    }

    /** One page between the models: its pixels, its regions with their English, and where its lettering is. */
    private class Work(val index: Int, val raster: Raster, val regions: List<PageRegion>, val core: BooleanArray)

    private suspend fun erase(pending: List<Work>): Map<Work, Erased> =
        sessions(PageModel.SAM_ENCODER, PageModel.SAM_DECODER) { (encoder, decoder) ->
            val sam = Sam(encoder, decoder)
            pending.associateWith { w ->
                currentCoroutineContext().ensureActive()
                val raster = w.raster
                sam.embed(raster).use { embedded ->
                    val cut = Segmenter { box, point ->
                        if (point != null) sam.point(embedded, point) else sam.box(embedded, box)
                    }
                    PageErase(raster.gray(), w.core, raster.width, raster.height, raw = raw, sam = cut)
                        .run(w.regions.map(::eraseRegion))
                }
            }
        }

    private suspend fun fill(pending: List<Work>, erased: Map<Work, Erased>): Map<Work, Raster> =
        sessions(PageModel.LAMA) { (session) ->
            val fill = PageFill(Lama(session)::fill)
            pending.associateWith { w ->
                currentCoroutineContext().ensureActive()
                fill.run(w.raster, erased.getValue(w).erase, erased.getValue(w).labels)
            }
        }

    /** [block] over sessions opened on [models], all closed after it, whatever it ends with. */
    private suspend fun <T> sessions(vararg models: PageModel, block: suspend (List<OrtSession>) -> T): T {
        val opened = mutableListOf<OrtSession>()
        try {
            models.forEach { opened += Onnx.session(fileOf(it)) }
            return block(opened)
        } finally {
            opened.forEach(OrtSession::close)
        }
    }

    companion object {
        /** Pages held through the three models at once: their pixels and masks, about 15 MB a page at 1000 x 1400. */
        private const val BATCH = 4

        /** A region as the erase takes it: its box in thousandths of the page, rounded as the spike rounded it. */
        fun eraseRegion(region: PageRegion) = EraseRegion(
            box = region.box.thousandths(),
            original = region.original,
            lettering = region.lettering,
            letterBox = region.letterBox?.thousandths(),
        )

        private fun PageBox.thousandths() = Box(t(left), t(top), t(right), t(bottom))

        private fun t(fraction: Float) = Math.rint(fraction * 1000.0).toInt()
    }
}
