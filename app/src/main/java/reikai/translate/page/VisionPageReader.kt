package reikai.translate.page

import ai.onnxruntime.OrtSession
import reikai.novel.translate.engine.ReadsImages
import reikai.translate.page.free.Onnx
import reikai.translate.page.free.TextDetector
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
) : PageReading {
    private val detector = TextDetector(session)

    // ONNX Runtime frees a closed session's memory at once, so a close must never overlap a detection still running
    private val lock = Any()
    private var closed = false

    override fun close() = synchronized(lock) {
        closed = true
        session.close()
    }

    override suspend fun read(page: Raster): PageRead {
        val found = synchronized(lock) {
            check(!closed) { "The page models were closed" }
            detector.detect(page)
        }
        val regions = PageReader(engine) { found.lines }.read(RasterPageImage(page), mode, target)
        return PageRead(regions, found.core)
    }

    companion object {
        fun open(fileOf: (PageModel) -> File, engine: ReadsImages, mode: PageMode, target: String) =
            VisionPageReader(Onnx.session(fileOf(PageModel.TEXT_DETECTOR)), engine, mode, target)
    }
}
