package reikai.translate.page

import reikai.translate.page.image.Box
import reikai.translate.page.image.Raster
import reikai.translate.page.image.TextBlocks

/**
 * Where two consecutive pages of one strip meet: a webtoon's slices, each a page, cut through a bubble as often as not.
 * Its band, the last page-width of the page above over the first of the page below, is read once and its crossing
 * regions drawn once, so both pages letter one reading of a bubble the cut split. Rules and reasons:
 * docs/dev/subsystems/manga-page-translation.md, "Strip slices".
 */
internal object Seams {

    /** The index a seam is kept under, never a page's: one less than minus the index of the page [above] it. */
    fun index(above: Int) = -1 - above

    /** Whether a page [above] (its width to its height) and the page [below] it are one strip cut in two. */
    fun joins(above: Pair<Int, Int>, below: Pair<Int, Int>) = above.first == below.first &&
        StripTiles.isStrip(above.first, above.second) && StripTiles.isStrip(below.first, below.second)

    /** The rows a seam's band takes from the page above, [aboveHeight] tall, of [width]: its last width at most. */
    fun aboveRows(width: Int, aboveHeight: Int) = aboveHeight - minOf(width, aboveHeight) until aboveHeight

    /** The rows a seam's band takes from the page below, [belowHeight] tall, of [width]: its first width at most. */
    fun belowRows(width: Int, belowHeight: Int) = 0 until minOf(width, belowHeight)

    /** The band across the seam of [above] over [below], one width; its line is [Raster.height] of [above]'s rows. */
    fun band(above: Raster, below: Raster): Raster {
        val top = above.rows(aboveRows(above.width, above.height))
        val bottom = below.rows(belowRows(below.width, below.height))
        return Raster(above.width, top.height + bottom.height, top.argb + bottom.argb)
    }

    /**
     * Whether the band's detected text [lines] lie on its seam [line]: one crossing it, or text ending within a glyph
     * above it with text starting within a glyph below it, a bubble's lines the cut fell between.
     */
    fun hasText(lines: List<Box>, line: Int): Boolean {
        if (lines.isEmpty()) return false
        val glyph = TextBlocks.glyphOf(lines)
        return lines.any { it.top < line && it.bottom > line } ||
            (
                lines.any { it.bottom <= line && it.bottom >= line - glyph } &&
                    lines.any { it.top >= line && it.top <= line + glyph }
                )
    }

    /** Whether [region], placed on a page by [onPage], is a seam's: it runs past the page's top or its foot. */
    fun isCrossing(region: PageRegion) = region.box.top < 0f || region.box.bottom > 1f

    /** Whether [region] is the seam's at the page's foot ([atFoot]), running past it, or at its top, past that. */
    fun isAt(region: PageRegion, atFoot: Boolean) = if (atFoot) region.box.bottom > 1f else region.box.top < 0f

    /**
     * The regions of a page with seams [atFoot] (one per seam) that the page draws itself: all but its seams', and the
     * halves of theirs it read alone ([isHalf]), which each seam's one draw letters instead.
     */
    fun own(regions: List<PageRegion>, atFoot: List<Boolean>): List<PageRegion> =
        regions.filterNot(::isCrossing).filterNot { region ->
            atFoot.any { foot -> isHalf(region, regions.filter { isAt(it, foot) }, foot) }
        }

    /** The regions of a band [height] tall that cross its seam [line], the only ones a seam keeps. */
    fun crossing(regions: List<PageRegion>, height: Int, line: Int) = regions.filter { r ->
        r.box.top * height < line && r.box.bottom * height > line
    }

    /**
     * [crossing], of a band whose [line] meets a page [pageHeight] tall [above] it or below it, in that page's own
     * fractions: running past 0 or 1 where it crosses into the other page.
     */
    fun onPage(crossing: PageRegion, bandHeight: Int, line: Int, pageHeight: Int, above: Boolean): PageRegion {
        // A band row on the page: the page above's last [line] rows are the band's first; the page below starts at it
        val offset = if (above) pageHeight - line else -line
        fun y(f: Float) = (offset + f * bandHeight) / pageHeight
        return crossing.copy(box = crossing.box.copy(top = y(crossing.box.top), bottom = y(crossing.box.bottom)))
    }

    /**
     * The rows of a seam's patch, [patchHeight] tall, that a page [width] by [height] lays over itself, and the page's
     * rows they go on: the band's top for the page above the seam ([atFoot]), its foot for the page below.
     */
    fun rowsOf(width: Int, height: Int, patchHeight: Int, atFoot: Boolean): Pair<IntRange, IntRange> =
        if (atFoot) {
            aboveRows(width, height).let { (0 until it.count()) to it }
        } else {
            belowRows(width, height).let { (patchHeight - it.count() until patchHeight) to it }
        }

    /** [onPage]'s [placed] back in the band's own fractions. */
    fun onBand(placed: PageRegion, bandHeight: Int, line: Int, pageHeight: Int, above: Boolean): PageRegion {
        val offset = if (above) pageHeight - line else -line
        fun y(f: Float) = (f * pageHeight - offset) / bandHeight
        return placed.copy(box = placed.box.copy(top = y(placed.box.top), bottom = y(placed.box.bottom)))
    }

    /**
     * Whether [own], a region a page read alone, is the page's half of one of [crossing] (in the page's fractions): it
     * meets that region and runs to the page's edge on the seam's side, [above] for the seam at its foot.
     */
    fun isHalf(own: PageRegion, crossing: List<PageRegion>, above: Boolean): Boolean {
        val atEdge = if (above) own.box.bottom >= 1f - EDGE else own.box.top <= EDGE
        return atEdge && crossing.any { c ->
            own.box.left < c.box.right && c.box.left < own.box.right &&
                own.box.top < c.box.bottom && c.box.top < own.box.bottom
        }
    }

    /**
     * The seam's patch: [drawn], the band as its crossing regions were erased and lettered, where that changed [band]
     * (grown by [GROW], so a stroke's soft edge goes with it), and clear elsewhere, so each page lays over itself only
     * what the seam's one draw changed.
     */
    fun patch(drawn: IntArray, band: Raster): IntArray {
        val w = band.width
        val h = band.height
        val changed = BooleanArray(w * h) { drawn[it] != band.argb[it] }
        val across = BooleanArray(w * h)
        for (y in 0 until h) {
            for (x in 0 until w) {
                if (!changed[y * w + x]) continue
                for (dx in maxOf(0, x - GROW)..minOf(w - 1, x + GROW)) across[y * w + dx] = true
            }
        }
        val grown = BooleanArray(w * h)
        for (y in 0 until h) {
            for (x in 0 until w) {
                if (!across[y * w + x]) continue
                for (dy in maxOf(0, y - GROW)..minOf(h - 1, y + GROW)) grown[dy * w + x] = true
            }
        }
        return IntArray(w * h) { if (grown[it]) drawn[it] else 0 }
    }

    // How near a page's edge, as a share of its height, a region the cut halved reaches: a glyph's foot short of it
    private const val EDGE = 0.05f

    // Pixels past a changed one a patch takes too
    private const val GROW = 2
}
