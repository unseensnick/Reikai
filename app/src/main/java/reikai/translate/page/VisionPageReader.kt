package reikai.translate.page

import ai.onnxruntime.OrtSession
import reikai.novel.translate.engine.ReadsImages
import reikai.translate.page.free.Onnx
import reikai.translate.page.free.TextDetector
import reikai.translate.page.image.Box
import reikai.translate.page.image.Raster
import reikai.translate.page.model.PageModel
import java.io.File

/**
 * Reads pages with an engine that looks at images, through [PageReader], which translates as it reads. The phone's
 * text detector still runs, for the lettering mask the erase reads and the lines [PageReader] finds missed text by.
 */
internal class VisionPageReader(
    private val session: OrtSession,
    private val engine: ReadsImages,
    private val mode: PageMode,
    /** The language the engine is asked to translate into, by its English name. */
    private val target: String,
    /** Check readings, or null while it is off or the page is not raw. */
    private val readingCheck: ReadingCheck? = null,
) : PageReading {
    private val detector = TextDetector(session)

    // ONNX Runtime frees a closed session's memory at once, so a close must never overlap a detection still running
    private val lock = Any()
    private var closed = false

    override fun close() {
        synchronized(lock) {
            closed = true
            session.close()
        }
        readingCheck?.close()
    }

    override suspend fun read(page: Raster): PageRead {
        val found = synchronized(lock) {
            check(!closed) { "The page models were closed" }
            detector.detect(page)
        }
        val image = RasterPageImage(page)
        val regions = PageReader(engine) { found.lines }.read(image, mode, target)
        return PageRead(readingCheck?.let { checked(it, page, image, found.lines, regions) } ?: regions, found.core)
    }

    // A region whose original both recognisers doubt is read again, its English with it, since the first English came
    // from the doubted reading
    private suspend fun checked(
        check: ReadingCheck,
        page: Raster,
        image: PageImage,
        lines: List<Box>,
        regions: List<PageRegion>,
    ): List<PageRegion> {
        val gray = page.gray()
        return ReadingCheck.checkedRegions(
            regions,
            page.width,
            page.height,
            doubts = { box, text -> check.doubts(page, gray, lines, box, text) },
        ) { box -> ReadingCheck.retranslate(engine, image, box, target) }
    }

    companion object {
        fun open(fileOf: (PageModel) -> File, engine: ReadsImages, mode: PageMode, target: String, checks: Boolean) =
            VisionPageReader(
                Onnx.session(fileOf(PageModel.TEXT_DETECTOR)),
                engine,
                mode,
                target,
                ReadingCheck.openIf(checks && mode == PageMode.RAW, fileOf),
            )
    }
}
