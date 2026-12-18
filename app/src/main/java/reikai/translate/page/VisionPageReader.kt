package reikai.translate.page

import reikai.translate.engine.LearnedName
import reikai.translate.engine.ReadsImages
import reikai.translate.page.free.Detection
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
) : DetectedReading {

    override suspend fun read(page: Raster, found: Detection): PageRead {
        val image = RasterPageImage(page)
        val blocks = PageTextBlocks { TextBlocks.of(page.gray(), found.lines, found.bubbles, page.width, page.height) }
        val regions = PageReader(engine, { found.lines }, blocks, terms, learn, to).read(image, mode, from, target)
        if (!checks || regions.none(ReadingCheck::isChecked)) return PageRead(regions, found.core)
        // Every vote on the phone first, then the re-reads with the phone let go; a vote reads only the page
        val votes = phone.run { session ->
            ReadingCheck.openIf(checks, session, fileOf)?.let { check ->
                val gray = page.gray()
                regions.filter(ReadingCheck::isChecked).associate {
                    val box = it.box.inPixels(page.width, page.height)
                    box to check.vote(page, gray, found.lines, box, it.original)
                }
            }
        } ?: return PageRead(regions, found.core)
        // A region whose original both recognisers doubt is read again, its English with it, since the first English
        // came from the doubted reading
        val checked = ReadingCheck.checkedRegions(regions, page.width, page.height, vote = votes::getValue) { box ->
            ReadingCheck.retranslate(engine, image, box, target, terms)
        }
        return PageRead(checked, found.core)
    }
}
