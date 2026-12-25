package reikai.translate.page

import reikai.translate.SoundMarks
import reikai.translate.page.image.Box

/**
 * What a reading made after Translate again takes from the one before it: a spot found empty ([PageRegion.foundEmpty])
 * is lettered with the line the old record has there, as text was seen in that place twice and its English was paid
 * for. Nothing else of the old reading comes back, so a line it invented can be corrected. Rules and reasons:
 * docs/dev/subsystems/manga-page-translation.md.
 */
internal object HeldText {

    /** Whether [regions] have a spot [over] would look up: a page's own, or a band's, never one a seam's band gave. */
    fun isWanted(regions: List<PageRegion>) = regions.any(::isSpot)

    /**
     * [read], a page or band [width] by [height], with each spot [held] has lines in English in the place of replaced by
     * them, each line once, and their marks for the erase. A line is left out where the English of [beside] covers over
     * half of it, or where it is not [free].
     */
    fun over(
        read: PageRead,
        held: PageRead,
        to: String,
        width: Int,
        height: Int,
        beside: List<PageRegion> = read.regions,
        free: (PageRegion) -> Boolean = { true },
    ): PageRead {
        val new = beside.filter { it.lettering.isNotBlank() }.map { it.box.inPixels(width, height) }
        fun isSamePlace(a: PageRegion, b: PageRegion): Boolean {
            return a.box.inPixels(width, height).overlap(b.box.inPixels(width, height)) > HALF
        }
        val lines = held.regions.filter { line ->
            !Seams.isCrossing(line) && hasEnglish(line, to) && !MissedText.isLeftOut(line, to) &&
                line.box.inPixels(width, height).let { covered(it, new) <= it.area * HALF } && free(line)
        }.map { it.copy(carried = true) }
        val placed = mutableListOf<PageRegion>()
        val regions = read.regions.flatMap { region ->
            val here = if (isSpot(region)) lines.filter { isSamePlace(it, region) } else emptyList()
            if (here.isEmpty()) listOf(region) else (here - placed.toSet()).also { placed += it }
        }
        if (placed.isEmpty()) return read
        val core = withMarks(read.core, held.core, placed.map { it.box }, width, height)
        return PageRead(regions, core, read.recorded, read.cutOff, read.bands, read.refused)
    }

    /** Whether [region] is lettered in words, not its own sound marks' punctuation alone. */
    fun hasEnglish(region: PageRegion, to: String) =
        region.lettering.isNotBlank() && region.lettering != SoundMarks.answerTo(region.original, to)

    private fun isSpot(region: PageRegion) = region.foundEmpty && !Seams.isCrossing(region)

    // The pixels of [box] inside any of [others]
    private fun covered(box: Box, others: List<Box>): Int {
        val over = others.filter { it.overlaps(box) }
        if (over.isEmpty()) return 0
        return (box.top until box.bottom).sumOf { y ->
            (box.left until box.right).count { x -> over.any { it.holds(x, y) } }
        }
    }

    // [core] with [held]'s marks inside [boxes], as Find text may have changed since and the erase would leave lettering
    // under the line. Rows are the mask's own, which a decoder may have rounded a pixel wider than [width]; as it was where
    // the two differ in size
    private fun withMarks(
        core: BooleanArray,
        held: BooleanArray,
        boxes: List<PageBox>,
        width: Int,
        height: Int,
    ): BooleanArray {
        val row = listOf(width, width + 1).singleOrNull { core.size % it == 0 && core.size / it in height..height + 1 }
        if (row == null || core.size != held.size) return core
        val marked = core.copyOf()
        val rows = core.size / row
        for (box in boxes.map { it.inPixels(row, rows).heldTo(Box(0, 0, row, rows)) }) {
            for (y in box.top until box.bottom) {
                for (i in y * row + box.left until y * row + box.right) if (held[i]) marked[i] = true
            }
        }
        return marked
    }

    // Above it, two boxes are one place, as the erase takes two regions for one text, and an old line is lettered anew
    private const val HALF = 0.5
}
