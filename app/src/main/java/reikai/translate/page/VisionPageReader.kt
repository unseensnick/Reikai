package reikai.translate.page

import reikai.translate.engine.LearnedName
import reikai.translate.page.free.Detection
import reikai.translate.page.image.Box
import reikai.translate.page.image.Raster
import reikai.translate.page.image.TextBlocks

/**
 * Reads pages with an engine that looks at images, through [PageReader], which translates as it reads. The phone's
 * text detector still runs, in its batch's step before any request, for the lettering mask the erase reads and the
 * blocks [PageReader] numbers on a raw page, so the phone is free while the engine answers.
 */
internal class VisionPageReader(
    private val engine: ImageQuestions,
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
    private val names: PageNames,
    private val learn: (suspend (List<LearnedName>, List<String>) -> Unit)?,
    /** The user's own instructions for the translations, as [PageReader] takes them. */
    private val instructions: String = "",
) : DetectedReading {

    override suspend fun read(page: Raster, found: Detection): Checking {
        val image = RasterPageImage(page)
        val blocks by lazy { TextBlocks.of(page.gray(), found.lines, found.bubbles, page.width, page.height) }
        val reader = PageReader(engine, { found.lines }, { blocks }, names, learn, to, instructions, found.bubbles)
        val regions = reader.read(image, mode, from, target)
        val second = reader.second
        val read = PageRead(regions, found.core, cutOff = second.cutOff, refused = second.refused)
        if (!checks || regions.none(ReadingCheck::isChecked)) return Checking.done(read)
        val lines = found.lines
        val (width, height) = page.width to page.height
        val wholes = reader.wholeBoxes
        fun boxOf(region: PageRegion) = wholes[region.box] ?: region.box.inPixels(width, height)
        val empty = regions.filter { it.box in reader.foundEmpty && MissedText.unanswered(it, to) }
        return object : Checking {
            override val read = read
            override val votes = true
            private var doubts: Map<Box, Vote>? = null

            // Every vote on the phone first, then the re-reads with the phone let go; a vote reads only the page
            override fun vote(raster: Raster, check: () -> ReadingCheck?) {
                doubts = check()?.let { opened ->
                    val gray = raster.gray()
                    regions.filter { it in empty || ReadingCheck.isChecked(it) }.associate {
                        val box = boxOf(it)
                        box to opened.vote(raster, gray, lines, box, it.original)
                    }
                }
            }

            // A region whose original both recognisers doubt is read again, its English with it, since the first
            // English came from the doubted reading
            override suspend fun checked(raster: Raster): PageRead {
                val votes = doubts ?: return read
                val image = RasterPageImage(raster)

                // A drawing read whole was read by the engine twice already, which one blank look does not outweigh
                fun mayGo(box: Box) = box !in wholes.values && ReadingCheck.isOnArt(box, blocks, found.bubbles)
                // The recognisers' silence says something only where they can read the page's script: they read no
                // Hangul, and Korean's own reads nothing of many a true sound effect
                val canHear = regions.none { MissedText.isKorean(it.original) } &&
                    regions.any { ReadingCheck.isChecked(it) && !votes.getValue(boxOf(it)).isUnheard }
                val gone = empty.filter { canHear && votes.getValue(boxOf(it)).isUnheard && mayGo(boxOf(it)) }
                val checked = ReadingCheck.checkedRegions(
                    regions - gone.toSet(),
                    ::boxOf,
                    votes::getValue,
                    ::mayGo,
                ) { box, first ->
                    ReadingCheck.retranslate(second, image, box, target, to, names.ofBox(first), instructions)
                }
                return PageRead(checked, read.core, cutOff = second.cutOff, refused = second.refused)
            }
        }
    }
}
