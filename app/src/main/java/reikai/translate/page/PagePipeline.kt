package reikai.translate.page

import ai.onnxruntime.OrtSession
import android.graphics.Bitmap
import android.graphics.Canvas
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import reikai.translate.Stopped
import reikai.translate.page.erase.BubbleShapes
import reikai.translate.page.erase.EraseRegion
import reikai.translate.page.erase.Erased
import reikai.translate.page.erase.Letters
import reikai.translate.page.erase.PageErase
import reikai.translate.page.fill.PageFill
import reikai.translate.page.free.BubbleDetector
import reikai.translate.page.free.Detection
import reikai.translate.page.free.Lama
import reikai.translate.page.free.Onnx
import reikai.translate.page.image.Box
import reikai.translate.page.image.Lines
import reikai.translate.page.image.Raster
import reikai.translate.page.letter.DrawnStyle
import reikai.translate.page.letter.LetterPainter
import reikai.translate.page.letter.Lettering
import reikai.translate.page.letter.NoteLayout
import reikai.translate.page.letter.WordedLetters
import reikai.translate.page.model.PageModel
import java.io.File

/**
 * Turns raw pages into lettered ones with the phone's own models, a batch at a time: each page read, then, once its
 * text has its English, erased, filled and lettered again. Each model is opened for its step and closed before the
 * next, since two of them together outgrow a small phone's memory; [phone] is held through each step and each draw,
 * so the runs sharing it hold one model at a time, and a read waiting on an engine holds neither it nor a session.
 * Every read and draw first takes its bytes from [shares]. A page that fails is its own, and a tall strip goes through
 * as its tiles ([StripTiles]).
 */
internal class PagePipeline(
    private val fileOf: (PageModel) -> File,
    private val painter: LetterPainter,
    /** Letters drawn lettering's English, in its own face. */
    private val notePainter: LetterPainter,
    /** Whether the pages are in their original language, rather than a scanlation lettered over it. */
    private val raw: Boolean,
    /** The kinds of text lettered; a region of any other is left as drawn, with no note. */
    private val kinds: Set<RegionKind>,
    private val phone: PhoneLock,
    private val shares: HeapShares,
    /** Letters a caption's English; [painter] itself until a caption font is picked. */
    private val captionPainter: LetterPainter = painter,
    /** How far the erase grows past the text, 1 as it always has. */
    private val eraseGrow: Double = 1.0,
) {

    /**
     * One page to draw: its pixels, read again here, its regions with their English as answered, each lettered as it is
     * [spelled], and where its lettering is; a cramped line of it is asked shorter only where it [shortens],
     * and of what is kept alone where [keptOnly].
     */
    class Drawing(
        val raster: suspend () -> Raster,
        val regions: List<PageRegion>,
        val core: BooleanArray,
        val shortens: Boolean = true,
        val keptOnly: Boolean = false,
        val spelled: (PageRegion) -> PageRegion = { it },
    )

    /** A page drawn, with each of its lines asked shorter, as it was answered, and what came for it, null for nothing. */
    class Lettered(val bitmap: Bitmap, val cramped: Map<String, String?> = emptyMap())

    // A step on the phone, its sessions closed with it: the only way a read reaches a model, so none loads per page
    private suspend fun <T> run(block: suspend (session: (PageModel) -> OrtSession) -> T): T =
        phone.step { sessions(block) }

    /**
     * Reads [count] pages by [reader], holding a share of the heap for all their [pixels]: every page decoded and its
     * lettering found by the detector [detecting] opens, in one step on the phone, so the batch's requests then go out
     * while another batch draws; [due] is done once that step ends. A failure that [ends] the batch is every later
     * page's, unread. A page of one tile whose [asks] refuses its detection, or whose earlier [needs] all failed, is
     * asked nothing. Once every page is asked, the votes take one more step and the re-reads follow, so the model
     * neither idles behind a draw nor answers two requests at once, and Check readings loads once a batch.
     */
    suspend fun read(
        reader: DetectedReading,
        detecting: (session: (PageModel) -> OrtSession) -> (Raster) -> Detection,
        count: Int,
        pixels: (Int) -> Long,
        page: suspend (Int) -> Raster,
        due: PhoneLock.Due,
        asks: (Int, Detection) -> Boolean = { _, _ -> true },
        needs: (Int) -> List<Int> = { emptyList() },
        ends: (Exception) -> Boolean,
    ): List<Result<PageRead>> = shares.taking(readBytes((0 until count).map(pixels))) {
        val found = try {
            run { session ->
                val detect = detecting(session)
                (0 until count).map { i -> attempt { page(i).let { it to detectTiles(detect, it) } } }
            }
        } finally {
            due.done()
        }
        val asked = pages(count, ends) { i, before ->
            // None of the pages it needs could use it
            val after = needs(i).map(before::get)
            if (after.isNotEmpty() && after.all { it.isFailure }) {
                return@pages Result.failure(after.first().exceptionOrNull()!!)
            }
            found[i].then { (raster, detected) ->
                val single = detected.singleOrNull()
                if (single != null &&
                    !asks(i, single)
                ) {
                    Checking.done(PageRead(emptyList(), single.core))
                } else {
                    readTiles(reader, raster, detected)
                } to raster
            }
        }
        // A batch an engine's answer ended asks it nothing more, each read kept as first answered
        if (asked.any { read -> (read.exceptionOrNull() as? Exception)?.let(ends) == true }) {
            return@taking asked.map { read -> read.map { (checking, _) -> checking.read } }
        }
        val voted = votes(asked)
        asked.zip(voted).map { (read, vote) ->
            read.then { (checking, raster) ->
                vote.getOrThrow()
                checking.checked(raster)
            }
        }
    }

    // Every page's votes in one step, its recognisers opened at the first vote, rather than a step per page and tile
    private suspend fun votes(asked: List<Result<Pair<Checking, Raster>>>): List<Result<Unit>> {
        if (asked.none { it.getOrNull()?.first?.votes == true }) return asked.map { Result.success(Unit) }
        return run { session ->
            val check by lazy { ReadingCheck.opened(session, fileOf) }
            asked.map { read ->
                currentCoroutineContext().ensureActive()
                read.then { (checking, raster) -> checking.vote(raster) { check } }
            }
        }
    }

    /**
     * Reads [count] pages by the reader [open] builds over the sessions of one step holding the phone for the batch,
     * since it reads on the models alone; its share is the largest page's, as it reads one page at a time, and [due]
     * is done once the step ends.
     */
    suspend fun readOnPhone(
        open: (session: (PageModel) -> OrtSession) -> PageReading,
        count: Int,
        pixels: (Int) -> Long,
        page: suspend (Int) -> Raster,
        due: PhoneLock.Due,
        ends: (Exception) -> Boolean,
    ): List<Result<PageRead>> = shares.taking(readBytes((0 until count).map(pixels))) {
        try {
            run { session ->
                val reader = open(session)
                pages(count, ends) { i, _ -> attempt { readTiles(reader, page(i)) } }
            }
        } finally {
            due.done()
        }
    }

    private suspend fun <T> pages(
        count: Int,
        ends: (Exception) -> Boolean,
        read: suspend (Int, List<Result<T>>) -> Result<T>,
    ): List<Result<T>> {
        var end: Exception? = null
        val done = ArrayList<Result<T>>(count)
        for (i in 0 until count) {
            done +=
                end?.let { Result.failure(it) } ?: read(i, done).onFailure { if (it is Exception && ends(it)) end = it }
        }
        return done
    }

    // A strip's tiles each read as a page, so a model sees text at a readable size rather than a squeezed strip
    private suspend fun readTiles(reader: PageReading, page: Raster): PageRead {
        val tiles = StripTiles.rows(page)
        if (tiles.size == 1) return reader.read(page)
        val reads = tiles.map { reader.read(page.rows(StripTiles.readRows(it, page.width, page.height))) }
        return StripTiles.joined(reads, tiles, page.width, page.height)
    }

    private fun detectTiles(detect: (Raster) -> Detection, page: Raster): List<Detection> {
        val tiles = StripTiles.rows(page)
        if (tiles.size == 1) return listOf(detect(page))
        return tiles.map { detect(page.rows(StripTiles.readRows(it, page.width, page.height))) }
    }

    private suspend fun readTiles(reader: DetectedReading, page: Raster, found: List<Detection>): Checking {
        val tiles = StripTiles.rows(page)
        if (tiles.size == 1) return reader.read(page, found.single())
        val width = page.width
        val height = page.height
        val rows = tiles.map { StripTiles.readRows(it, width, height) }
        val reads = rows.mapIndexed { i, tile -> reader.read(page.rows(tile), found[i]) }
        // Each tile cut again from the page as it is voted and read again, rather than its copy held through the batch
        return object : Checking {
            override val read get() = StripTiles.joined(reads.map { it.read }, tiles, width, height)

            override val votes = reads.any { it.votes }

            override fun vote(raster: Raster, check: () -> ReadingCheck?) = reads.zip(rows).forEach { (read, tile) ->
                if (read.votes) read.vote(raster.rows(tile), check)
            }

            override suspend fun checked(raster: Raster) = StripTiles.joined(
                reads.zip(rows).map { (read, tile) -> read.checked(raster.rows(tile)) },
                tiles,
                width,
                height,
            )
        }
    }

    /**
     * Each of [pages] drawn with its English, holding [bytes] of the heap; throws [Stopped] before each model once
     * nobody is [wanted] any more. The English of lines the lettering finds cramped goes to [shorter], once for the
     * batch's pages that may ask and once for those that are [Drawing.keptOnly], with the phone let go, and is lettered
     * shorter where it answers so.
     */
    suspend fun draw(
        wanted: () -> Boolean,
        pages: List<Drawing>,
        bytes: Long,
        shorter: (suspend (lines: List<String>, keptOnly: Boolean) -> List<String?>)? = null,
    ): List<Result<Lettered>> = phone.draw(shares, bytes) { held -> drawn(wanted, pages, held, shorter) }

    private suspend fun drawn(
        wanted: () -> Boolean,
        pages: List<Drawing>,
        held: PhoneLock.Held,
        shorter: (suspend (lines: List<String>, keptOnly: Boolean) -> List<String?>)?,
    ): List<Result<Lettered>> {
        // Asked before the pages are decoded, as a draw nobody wants after waiting for the phone decodes nothing
        if (!wanted()) throw Stopped()
        // A strip's tiles each go through as a page, and are stitched back into it at the end
        val split = pages.map { w -> attempt { StripTiles.split(w.raster(), w.regions, w.core) } }
        if (!wanted()) throw Stopped()
        val tiles = split.flatMap { it.getOrNull().orEmpty() }
        val pageOf = split.zip(pages).flatMap { (own, page) -> List(own.getOrNull().orEmpty().size) { page } }
        val erased = sessions { session ->
            val detector = BubbleDetector(session(PageModel.BUBBLE_DETECTOR))
            tiles.zip(pageOf) { tile, page ->
                currentCoroutineContext().ensureActive()
                attempt { erase(detector, tile, tile.regions.map(page.spelled)) }
            }
        }
        if (!wanted()) throw Stopped()
        // The detector is closed and LaMa not yet open, so a read waiting for its step takes it here, not after the draw
        held.handOver()
        val filled = sessions { session ->
            val fill = PageFill(Lama(session(PageModel.LAMA))::fill)
            tiles.zip(erased).map { (tile, marks) ->
                currentCoroutineContext().ensureActive()
                marks.then { fill.run(tile.raster, it.erase, it.labels, it.wiped) }
            }
        }
        val laid = filled.mapIndexed { i, raster ->
            raster.then { laidOut(it, erased[i].getOrThrow(), tiles[i].regions, pageOf[i].spelled) }
        }
        val shorterOf = listOf(false, true).associateWith { keptOnly ->
            val asking = laid.filterIndexed { i, _ -> pageOf[i].let { it.shortens && it.keptOnly == keptOnly } }
            shorter?.let { ask -> shorterLines(asking, { ask(it, keptOnly) }, held) }.orEmpty()
        }
        val lettered = laid.mapIndexed { i, tile ->
            tile.then {
                if (!pageOf[i].shortens) return@then Lettered(letter(it, emptyMap()))
                val came = shorterOf.getValue(pageOf[i].keptOnly)
                Lettered(letter(it, came), it.worded.cramped.associateWith(came::get))
            }
        }
        var next = 0
        return split.map { page ->
            page.then { own ->
                val drawn = lettered.subList(next, next + own.size)
                next += own.size
                val tiles = drawn.map { it.getOrThrow() }
                val cramped = tiles.flatMap { it.cramped.entries }.associate { it.toPair() }
                Lettered(stitched(tiles.map { it.bitmap }, own.map { it.rows }), cramped)
            }
        }
    }

    // The bubbles are found again here rather than kept with the read, so a page read before still draws (0.7 s a page)
    private fun erase(detector: BubbleDetector, tile: StripTiles.Tile, regions: List<PageRegion>): Erased {
        val raster = tile.raster
        val gray = raster.gray()
        val found = detector.detect(raster)
        val shapes = BubbleShapes(gray, tile.core, raster.width, raster.height, found.bubbles, found.onArt)
        return PageErase(
            gray,
            tile.core,
            raster.width,
            raster.height,
            raw = raw,
            shapes = shapes,
            colours = raster.argb,
            grow = eraseGrow,
        )
            .run(
                regions.map {
                    eraseRegion(it, leftOut = isLeftOut(it, kinds, found.bubbles, raster.width, raster.height))
                },
            )
    }

    // A filled tile's lettering laid out, before any cramped line is asked to be shorter
    private class Laid(val raster: Raster, val marks: Erased, val worded: WordedLetters)

    private fun laidOut(
        raster: Raster,
        marks: Erased,
        regions: List<PageRegion>,
        spelled: (PageRegion) -> PageRegion,
    ) = Laid(
        raster,
        marks,
        WordedLetters(marks.letters, regions, spelled) { letters ->
            Lettering(painter, captionPainter)
                .laid(letters, marks.labels, marks.drawings, raster.gray(), raster.width, raster.height)
        },
    )

    // Each cramped line's shorter English, asked once for the batch with the phone let go while the request is out
    private suspend fun shorterLines(
        laid: List<Result<Laid>>,
        shorter: suspend (List<String>) -> List<String?>,
        held: PhoneLock.Held,
    ): Map<String, String> {
        val lines = laid.mapNotNull { it.getOrNull() }.flatMap { it.worded.cramped }.distinct()
        if (lines.isEmpty()) return emptyMap()
        val answers = held.away { shorter(lines) }
        return lines.zip(answers).mapNotNull { (line, short) -> short?.let { line to it } }.toMap()
    }

    // A cramped line with nothing in [shorter] is lettered as it was laid
    private fun letter(tile: Laid, shorter: Map<String, String>): Bitmap {
        val raster = tile.raster
        val marks = tile.marks
        val lines = tile.worded.lines(shorter)
        // Made mutable at once rather than copied from an immutable one, which would be a second full page left to GC
        val bitmap = Bitmap.createBitmap(raster.width, raster.height, Bitmap.Config.ARGB_8888).apply {
            setPixels(raster.argb, 0, raster.width, 0, 0, raster.width, raster.height)
        }
        // In one pass while captions share the font, so a page draws as it did before there was a caption font
        if (captionPainter === painter) {
            painter.draw(bitmap, lines)
        } else {
            painter.draw(bitmap, lines.filterNot { it.caption })
            captionPainter.draw(bitmap, lines.filter { it.caption })
        }
        if (marks.drawn.isNotEmpty()) {
            val set = lines.map { line ->
                val half =
                    (if (line.caption) captionPainter else painter).width(line.text, line.size) / 2 + line.outline
                Box(
                    (line.mid - half).toInt(),
                    line.top.toInt() - line.outline,
                    (line.mid + half).toInt() + 1,
                    (line.top + line.size * Lettering.LINE_HEIGHT).toInt() + line.outline + 1,
                )
            }
            val borders = Lines.panelBorders(raster.gray(), raster.width, raster.height)
            val notes = NoteLayout(
                notePainter,
            ).place(marks.drawn, borders, marks.labels, set, raster.width, raster.height)
            notePainter.drawNotes(
                bitmap,
                notes.map {
                    it.copy(style = it.style.readableOn(DrawnStyle.groundOf(raster.argb, raster.width, it.box)))
                },
            )
        }
        return bitmap
    }

    // The only way a session is opened, so every one is closed with its batch
    private suspend fun <T> sessions(block: suspend (session: (PageModel) -> OrtSession) -> T): T =
        sessions({ Onnx.session(fileOf(it)) }, block)

    companion object {
        /**
         * What a batch of pages of [pixels] holds of the heap while it is read: each page its pixels and the detector's
         * mask of its lettering (5 bytes a pixel) through every request, and the page in hand its working room (10): a
         * strip's tile, the greys a reader groups lines or votes by, the masks lines are grouped into blocks by.
         * Votes take their own step once every request is answered, so a vote is the page in hand, never beside one.
         */
        fun readBytes(pixels: List<Long>): Long =
            HELD_READ_BYTES * pixels.sum() + WORK_READ_BYTES * pixels.max()

        private const val HELD_READ_BYTES = 5L
        private const val WORK_READ_BYTES = 10L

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
        fun eraseRegion(region: PageRegion, leftOut: Boolean) = EraseRegion(
            box = region.box.thousandths(),
            original = region.original,
            lettering = region.lettering,
            letterBox = region.letterBox?.thousandths(),
            // Drawn lettering takes the regions inside it along, and an empty spot may lie round an answered line
            drawing = region.drawing && !region.foundEmpty,
            whole = region.whole,
            leftOut = leftOut,
            unread = region.unread || region.foundEmpty,
            caption = region.kind == RegionKind.CAPTION,
        )

        /**
         * Whether [region] is of a kind not among the lettered [kinds]: the read's kind, else speech when its middle
         * is in one of the draw's detected [bubbles] and a sound effect on the art. Kindless are the phone's and the
         * led readers' regions, text outside every block given no kind, and a record kept before kinds were, so an
         * engine's older pages are split by the bubbles too rather than all taken for sound effects. One left
         * unanswered, or found empty, is left out whatever it is, or a translated neighbour's sweep could take its text.
         */
        fun isLeftOut(
            region: PageRegion,
            kinds: Set<RegionKind>,
            bubbles: List<Box>,
            width: Int,
            height: Int,
        ): Boolean {
            if (region.unread || region.foundEmpty) return true
            val kind = region.kind ?: RegionKind.at(region.box.inPixels(width, height), bubbles)
            return kind !in kinds
        }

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

/** A page's lettered tiles drawn back into one page, each at its [rows], each tile recycled once drawn. */
internal fun stitched(drawn: List<Bitmap>, rows: List<IntRange>): Bitmap {
    if (drawn.size == 1) return drawn.single()
    val page = Bitmap.createBitmap(drawn.first().width, rows.last().last + 1, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(page)
    drawn.zip(rows).forEach { (bitmap, at) ->
        canvas.drawBitmap(bitmap, 0f, at.first.toFloat(), null)
        bitmap.recycle()
    }
    return page
}
