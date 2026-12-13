package reikai.translate.page

import ai.onnxruntime.OrtSession
import reikai.translate.engine.ReadsImages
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
    session: OrtSession,
    private val engine: ReadsImages,
    private val mode: PageMode,
    /** The page's language, which decides whether a region with no original read was invented. */
    private val from: String,
    /** The language the engine is asked to translate into, by its English name. */
    private val target: String,
    /** Check readings, or null while it is off or the page is not raw. */
    private val readingCheck: ReadingCheck? = null,
) : PageReading {
    private val detector = TextDetector(session)

    override suspend fun read(page: Raster): PageRead {
        val found = detector.detect(page)
        val image = RasterPageImage(page)
        val regions = PageReader(engine) { found.lines }.read(image, mode, from, target)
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
            vote = { box -> check.vote(page, gray, lines, box) },
        ) { box -> ReadingCheck.retranslate(engine, image, box, target) }
    }

    companion object {
        fun open(
            session: (PageModel) -> OrtSession,
            fileOf: (PageModel) -> File,
            engine: ReadsImages,
            mode: PageMode,
            from: String,
            target: String,
            checks: Boolean,
        ) = VisionPageReader(
            session(PageModel.TEXT_DETECTOR),
            engine,
            mode,
            from,
            target,
            ReadingCheck.openIf(checks && mode == PageMode.RAW, session, fileOf),
        )
    }
}
