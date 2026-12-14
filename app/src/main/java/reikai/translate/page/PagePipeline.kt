package reikai.translate.page

import ai.onnxruntime.OrtSession
import android.graphics.Bitmap
import android.graphics.Canvas
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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
import reikai.translate.page.image.Lines
import reikai.translate.page.image.Raster
import reikai.translate.page.letter.LetterPainter
import reikai.translate.page.letter.Lettering
import reikai.translate.page.letter.NoteLayout
import reikai.translate.page.model.PageModel
import java.io.File

/**
 * Turns raw pages into lettered ones with the phone's own models, a batch at a time: each page read by a reader
 * opened once for the batch, then, once its text has its English, erased, filled and lettered again. Each model is
 * opened for the batch and closed before the next, since two of them together outgrow a small phone's memory, and
 * [work] is held through the read and through the whole draw, pixels decoded included, so the runs sharing it hold
 * one batch's pages and one model at a time. A page that fails is its own: the rest of its batch goes on. A tall strip
 * goes through as its tiles ([StripTiles]), each a page to the models.
 */
internal class PagePipeline(
    private val fileOf: (PageModel) -> File,
    private val painter: LetterPainter,
    /** Whether the pages are in their original language, rather than a scanlation lettered over it. */
    private val raw: Boolean,
    private val work: Mutex,
) {

    /** One page to draw: its pixels, read again here, its regions with their English, and where its lettering is. */
    class Drawing(val raster: suspend () -> Raster, val regions: List<PageRegion>, val core: BooleanArray)

    /**
     * Reads [count] pages by the reader [open] builds over the sessions it is handed, all closed after the batch; a
     * failure that [ends] the batch is every later page's, unread.
     */
    suspend fun read(
        open: (session: (PageModel) -> OrtSession) -> PageReading,
        count: Int,
        page: suspend (Int) -> Raster,
        ends: (Exception) -> Boolean,
    ): List<Result<PageRead>> = work.withLock {
        sessions { session ->
            val reader = open(session)
            var end: Exception? = null
            (0 until count).map { i ->
                end?.let { return@map Result.failure<PageRead>(it) }
                attempt { readTiles(reader, page(i)) }.onFailure { if (it is Exception && ends(it)) end = it }
            }
        }
    }

    // A strip's tiles each read as a page, so a model sees text at a readable size rather than a squeezed strip
    private suspend fun readTiles(reader: PageReading, page: Raster): PageRead {
        val tiles = StripTiles.rows(page)
        if (tiles.size == 1) return reader.read(page)
        val reads = tiles.map { reader.read(page.rows(StripTiles.readRows(it, page.width, page.height))) }
        return StripTiles.joined(reads, tiles, page.width, page.height)
    }

    /** Each of [pages] drawn with its English; throws [Stopped] before each model once nobody is [wanted] any more. */
    suspend fun draw(wanted: () -> Boolean, pages: List<Drawing>): List<Result<Bitmap>> = work.withLock {
        // A strip's tiles each go through as a page, and are stitched back into it at the end
        val split = pages.map { w -> attempt { StripTiles.split(w.raster(), w.regions, w.core) } }
        if (!wanted()) throw Stopped()
        val tiles = split.flatMap { it.getOrNull().orEmpty() }
        val erased = sessions { session ->
            val sam = Sam(session(PageModel.SAM_ENCODER), session(PageModel.SAM_DECODER))
            tiles.map { tile ->
                currentCoroutineContext().ensureActive()
                attempt { erase(sam, tile) }
            }
        }
        if (!wanted()) throw Stopped()
        val filled = sessions { session ->
            val fill = PageFill(Lama(session(PageModel.LAMA))::fill)
            tiles.zip(erased).map { (tile, marks) ->
                currentCoroutineContext().ensureActive()
                marks.then { fill.run(tile.raster, it.erase, it.labels) }
            }
        }
        val lettered = filled.zip(erased).map { (raster, marks) -> raster.then { letter(it, marks.getOrThrow()) } }
        var next = 0
        split.map { page ->
            page.then { own ->
                val drawn = lettered.subList(next, next + own.size)
                next += own.size
                stitched(drawn.map { it.getOrThrow() }, own)
            }
        }
    }

    private fun erase(sam: Sam, tile: StripTiles.Tile): Erased = sam.embed(tile.raster).use { embedded ->
        val cut = Segmenter { box, point -> if (point != null) sam.point(embedded, point) else sam.box(embedded, box) }
        val raster = tile.raster
        PageErase(raster.gray(), tile.core, raster.width, raster.height, raw = raw, sam = cut)
            .run(tile.regions.map(::eraseRegion))
    }

    // A page's lettered tiles drawn back into one page, each where its rows are
    private fun stitched(drawn: List<Bitmap>, tiles: List<StripTiles.Tile>): Bitmap {
        if (drawn.size == 1) return drawn.single()
        val page = Bitmap.createBitmap(drawn.first().width, tiles.last().rows.last + 1, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(page)
        drawn.zip(tiles).forEach { (bitmap, tile) ->
            canvas.drawBitmap(bitmap, 0f, tile.rows.first.toFloat(), null)
            bitmap.recycle()
        }
        return page
    }

    private fun letter(raster: Raster, marks: Erased): Bitmap {
        val gray = raster.gray()
        val lines = Lettering(painter).lay(marks.letters, marks.labels, gray, raster.width, raster.height)
        val bitmap = Bitmap.createBitmap(raster.argb, raster.width, raster.height, Bitmap.Config.ARGB_8888)
            .copy(Bitmap.Config.ARGB_8888, true)
        painter.draw(bitmap, lines)
        if (marks.drawn.isNotEmpty()) {
            val set = lines.map { line ->
                val half = painter.width(line.text, line.size) / 2 + line.outline
                Box(
                    (line.mid - half).toInt(),
                    line.top.toInt() - line.outline,
                    (line.mid + half).toInt() + 1,
                    (line.top + line.size * Lettering.LINE_HEIGHT).toInt() + line.outline + 1,
                )
            }
            val borders = Lines.panelBorders(gray, raster.width, raster.height)
            painter.drawNotes(
                bitmap,
                NoteLayout(painter).place(marks.drawn, borders, marks.labels, set, raster.width, raster.height),
            )
        }
        return bitmap
    }

    // The only way a session is opened, so every one is closed with its batch
    private suspend fun <T> sessions(block: suspend (session: (PageModel) -> OrtSession) -> T): T =
        sessions({ Onnx.session(fileOf(it)) }, block)

    companion object {
        /**
         * [block] handed a way to open sessions through [open], every one it opened closed after it, whatever it ends
         * with: an Error (out of memory opening the next model) too, or the sessions before it stay held.
         */
        internal suspend fun <S : AutoCloseable, T> sessions(
            open: (PageModel) -> S,
            block: suspend (session: (PageModel) -> S) -> T,
        ): T {
            val opened = mutableListOf<S>()
            try {
                return block { open(it).also(opened::add) }
            } finally {
                opened.forEach(AutoCloseable::close)
            }
        }

        /** A region as the erase takes it: its box in thousandths of the page, rounded as the spike rounded it. */
        fun eraseRegion(region: PageRegion) = EraseRegion(
            box = region.box.thousandths(),
            original = region.original,
            lettering = region.lettering,
            letterBox = region.letterBox?.thousandths(),
            drawing = region.drawing,
        )

        private fun PageBox.thousandths() = Box(t(left), t(top), t(right), t(bottom))

        private fun t(fraction: Float) = Math.rint(fraction * 1000.0).toInt()
    }
}

// A page's own failure, never a cancellation, which stops the whole batch
private inline fun <T> attempt(block: () -> T): Result<T> = try {
    Result.success(block())
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    Result.failure(e)
}

private inline fun <T, R> Result<T>.then(block: (T) -> R): Result<R> =
    fold({ attempt { block(it) } }, { Result.failure(it) })
