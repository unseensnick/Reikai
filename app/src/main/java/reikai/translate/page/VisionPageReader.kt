package reikai.translate.page

import reikai.translate.engine.LearnedName
import reikai.translate.engine.ReadsImages
import reikai.translate.page.free.Detection
import reikai.translate.page.image.Box
import reikai.translate.page.image.Raster
import reikai.translate.page.image.TextBlocks
import reikai.translate.page.model.PageModel
import java.io.File

/**
 * Reads pages with an engine that looks at images, through [PageReader], which translates as it reads. The phone's
 * text detector still runs, in its batch's step before any request, for the lettering mask the erase reads and the
 * blocks [PageReader] numbers on a raw page, so the phone is free while the engine answers.
 */
internal class VisionPageReader(
    private val phone: PhoneStep,
    private val fileOf: (PageModel) -> File,
    private val engine: ReadsImages,
    private val mode: PageMode,
    /** The page's language, which decides whether a region with no original read was invented. */
    private val from: String,
    /** The language the engine is asked to translate into, by its English name. */
    private val target: String,
    /** The same language by its code, which each region's answer is judged against. */
    private val to: String,
    /** Check readings, on only for a raw page. */
    private val checks: Boolean,
    /** The series' names a raw page's read is told and learns, as [PageReader] takes them. */
    private val terms: List<Pair<String, String>>,
    private val learn: (suspend (List<LearnedName>, Int) -> Unit)?,
    /** The user's own instructions for the translations, as [PageReader] takes them. */
    private val instructions: String = "",
) : DetectedReading {

    override suspend fun read(page: Raster, found: Detection): Checking {
        val image = RasterPageImage(page)
        val blocks = PageTextBlocks { TextBlocks.of(page.gray(), found.lines, found.bubbles, page.width, page.height) }
        val regions = PageReader(engine, {
            found.lines
        }, blocks, terms, learn, to, instructions).read(image, mode, from, target)
        val read = PageRead(regions, found.core)
        if (!checks || regions.none(ReadingCheck::isChecked)) return Checking.done(read)
        val lines = found.lines
        return object : Checking {
            override val read = read
            private var votes: Map<Box, (String) -> Int>? = null

            // Every vote on the phone first, then the re-reads with the phone let go; a vote reads only the page
            override suspend fun vote(raster: Raster) {
                votes = phone.run { session ->
                    ReadingCheck.openIf(checks, session, fileOf)?.let { check ->
                        val gray = raster.gray()
                        regions.filter(ReadingCheck::isChecked).associate {
                            val box = it.box.inPixels(raster.width, raster.height)
                            box to check.vote(raster, gray, lines, box, it.original)
                        }
                    }
                }
            }

            // A region whose original both recognisers doubt is read again, its English with it, since the first
            // English came from the doubted reading
            override suspend fun checked(raster: Raster): PageRead {
                val votes = votes ?: return read
                val image = RasterPageImage(raster)
                val checked = ReadingCheck.checkedRegions(regions, raster.width, raster.height, votes::getValue) {
                    ReadingCheck.retranslate(engine, image, it, target, terms, instructions)
                }
                return PageRead(checked, read.core)
            }
        }
    }
}
