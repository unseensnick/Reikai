package reikai.translate.page.replay

import org.robolectric.RuntimeEnvironment
import reikai.translate.engine.AiContract
import reikai.translate.page.ImageQuestions
import reikai.translate.page.PageMode
import reikai.translate.page.PagePipeline
import reikai.translate.page.PageReader
import reikai.translate.page.PageRegion
import reikai.translate.page.RasterPageImage
import reikai.translate.page.RegionKind
import reikai.translate.page.erase.BubbleShapes
import reikai.translate.page.erase.PageErase
import reikai.translate.page.fill.PageFill
import reikai.translate.page.free.TextDetector
import reikai.translate.page.image.Box
import reikai.translate.page.image.Lines
import reikai.translate.page.image.Raster
import reikai.translate.page.image.TextBlock
import reikai.translate.page.image.TextBlocks
import reikai.translate.page.letter.LetterPainter
import reikai.translate.page.letter.Lettering
import reikai.translate.page.letter.NoteLayout
import java.io.File
import javax.imageio.ImageIO

/** A public test page in [folder], read and lettered as a chapter's page is, by the app's code at its default settings. */
internal class ReplayPage(folder: File) {

    val raster = ImageIO.read(File(folder, "page.png")).let { image ->
        Raster(image.width, image.height, image.getRGB(0, 0, image.width, image.height, null, 0, image.width))
    }
    private val width = raster.width
    private val height = raster.height
    private val gray = raster.gray()

    private fun linesOf(found: PageRecording) = TextDetector.lines(found.core(gray.size), width, height)

    fun noted() = NotedPage(RasterPageImage(raster))

    fun blocks(found: PageRecording): List<TextBlock> =
        TextBlocks.of(gray, linesOf(found), found.bubbles.map { it.box() }, width, height)

    /** As [reikai.translate.page.VisionPageReader] reads it with Check readings off, a new series with no names yet. */
    suspend fun read(found: PageRecording, page: NotedPage, answers: ImageQuestions): List<PageRegion> = PageReader(
        engine = answers,
        textLines = { linesOf(found) },
        textBlocks = { blocks(found) },
        learn = { _, _, _ -> },
        to = TARGET,
        bubbles = found.bubbles.map { it.box() },
    ).read(
        page,
        if (found.overlaid) PageMode.OVERLAID else PageMode.RAW,
        found.from,
        AiContract.languageName(TARGET),
    )

    /**
     * [regions] erased, filled and lettered as [PagePipeline] draws them, in its fonts. Two things stand in for the
     * phone: LaMa's art behind a hole is the average of the patch round it, which only the lettering's look at the
     * ground reads, and a cramped line is never asked shorter.
     */
    fun lettered(found: PageRecording, regions: List<PageRegion>): Lettered {
        val core = found.core(gray.size)
        val bubbles = found.bubbles.map { it.box() }
        val shapes = BubbleShapes(gray, core, width, height, bubbles, found.onArt.map { it.box() })
        val kinds = RegionKind.entries.toSet()
        val marks = PageErase(gray, core, width, height, raw = !found.overlaid, raster.argb, shapes = shapes).run(
            regions.map {
                PagePipeline.eraseRegion(it, leftOut = PagePipeline.isLeftOut(it, kinds, bubbles, width, height))
            },
        )
        val filled = PageFill(::plain).run(raster, marks.erase, marks.labels, marks.wiped).gray()
        val assets = RuntimeEnvironment.getApplication().assets
        val painter = LetterPainter.bundled(assets)
        val set = Lettering(painter).lay(marks.letters, marks.labels, marks.drawings, filled, width, height).map {
            val half = painter.width(it.text, it.size) / 2
            English(
                it.text,
                Box(
                    (it.mid - half).toInt(),
                    it.top.toInt(),
                    (it.mid + half).toInt(),
                    (it.top + it.size * Lettering.LINE_HEIGHT).toInt(),
                ),
            )
        }
        val notes = NoteLayout(LetterPainter.bundledDrawn(assets)).place(
            marks.drawn,
            Lines.panelBorders(filled, width, height),
            marks.labels,
            set.map { it.box },
            width,
            height,
        ).map { note -> English(note.lines.joinToString(" ") { it.text }, note.box) }
        return Lettered(set, notes, BooleanArray(core.size) { core[it] && !marks.erase[it] }, core, width)
    }

    private fun plain(planes: Array<IntArray>, hole: BooleanArray, width: Int, height: Int) =
        Array(planes.size) { c ->
            val round = hole.indices.filterNot(hole::get).map { planes[c][it] }
            val mean = if (round.isEmpty()) 255 else round.average().toInt()
            IntArray(width * height) { if (hole[it]) mean else planes[c][it] }
        }

    companion object {
        private const val TARGET = "en"

        /** The test pages in [root]. */
        fun folders(root: File) = root.listFiles { f -> File(f, "page.png").exists() }.orEmpty().sortedBy { it.name }
    }
}

/** A piece of English on the page and what it covers. */
internal class English(val text: String, val box: Box)

/** A page's [lines] of English, its [notes] beside drawn lettering, and its original text, [core], as it was [left]. */
internal class Lettered(
    val lines: List<English>,
    val notes: List<English>,
    private val left: BooleanArray,
    private val core: BooleanArray,
    private val width: Int,
) {
    /** The share of the original text in [box] the page still shows. */
    fun leftIn(box: Box): Double {
        val text = core.indices.filter { core[it] && box.holdsIndex(it, width) }
        return if (text.isEmpty()) 0.0 else text.count(left::get).toDouble() / text.size
    }
}
