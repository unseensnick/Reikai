package reikai.translate.page

import reikai.translate.page.image.Raster
import kotlin.math.abs

/**
 * A tall strip cut into page-shaped tiles, each read, erased, filled and lettered as a page: a whole strip squeezed into
 * a vision model's image or the bubble detector's square loses its text, and wipes art it takes for text. A page no taller than [TALL]
 * widths is one tile, itself, so it is handled exactly as before.
 */
internal object StripTiles {

    /** One tile: its rows of the page, its pixels, the regions whose middle it holds, and its part of the core. */
    class Tile(val rows: IntRange, val raster: Raster, val regions: List<PageRegion>, val core: BooleanArray)

    // Each cut falls at least a width below the last, so a page with no width is never cut
    fun isStrip(width: Int, height: Int) = width > 0 && height > TALL * width

    /**
     * Each tile's rows of [page], top to bottom, covering it once, none shorter than a width. A cut falls in the middle
     * of the evenest run of rows outside [avoid] between one and [TALL] widths below the last, the run nearest [TILE]
     * widths, so it lands in a gutter rather than through lettering.
     */
    fun rows(page: Raster, avoid: List<IntRange> = emptyList()): List<IntRange> = rows(page, avoid, Int.MAX_VALUE)

    /**
     * A strip's rows as [rows] cuts them, for a reader that shrinks an image taller than [side]: each tile short enough
     * that its [readRows] fit [side], so it is read at full size, and none shorter than half the longest it may be. A
     * strip as wide as [side] is shrunk to it whatever its tiles, so it is cut as [rows] cuts it.
     */
    fun rows(page: Raster, side: Int): List<IntRange> = rows(page, emptyList(), side)

    private fun rows(page: Raster, avoid: List<IntRange>, side: Int): List<IntRange> {
        val width = page.width
        if (!isStrip(width, page.height)) return listOf(0 until page.height)
        val tiles = mutableListOf<IntRange>()
        val tall = (TALL * width).toInt()
        val longest = if (width >= side) tall else minOf(tall, side - 2 * margin(width))
        val shortest = minOf(width, longest / 2)
        var top = 0
        while (page.height - top > longest) {
            val cut = cutBelow(page, top, avoid, shortest, longest)
            tiles += top until cut
            top = cut
        }
        tiles += top until page.height
        return tiles
    }

    /** The rows a tile at [rows] is read over: a quarter width more each side, so a line its cut runs through is whole. */
    fun readRows(rows: IntRange, width: Int, height: Int): IntRange {
        val margin = margin(width)
        return maxOf(0, rows.first - margin)..minOf(height - 1, rows.last + margin)
    }

    private fun margin(width: Int) = (OVERLAP * width).toInt()

    /**
     * [reads] of the tiles at [tiles], each read over its [readRows], as one read of the whole [width] by [height]
     * page: a region is kept by the tile holding its middle, so one read in two tiles' overlap is kept once.
     */
    fun joined(reads: List<PageRead>, tiles: List<IntRange>, width: Int, height: Int): PageRead {
        if (tiles.size == 1) return reads.single()
        val core = BooleanArray(width * height)
        val regions = reads.zip(tiles).flatMap { (read, rows) ->
            val over = readRows(rows, width, height)
            read.core.copyInto(
                core,
                rows.first * width,
                (rows.first - over.first) * width,
                (rows.last + 1 - over.first) * width,
            )
            read.regions.map { region -> region.alongY { (over.first + it * over.count()) / height } }
                .filter { middleRow(it, height) in rows }
        }
        return PageRead(regions, core)
    }

    /** [page], read as [regions] with [core], as its tiles, cut where no region's rows are where the page allows. */
    fun split(page: Raster, regions: List<PageRegion>, core: BooleanArray): List<Tile> {
        val height = page.height
        val lettered = regions.map { region ->
            val box = region.letterBox?.let { minOf(it.top, region.box.top) to maxOf(it.bottom, region.box.bottom) }
                ?: (region.box.top to region.box.bottom)
            (box.first * height).toInt()..(box.second * height).toInt()
        }
        val tiles = rows(page, lettered)
        if (tiles.size == 1) return listOf(Tile(tiles.single(), page, regions, core))
        return tiles.map { rows ->
            Tile(
                rows,
                page.rows(rows),
                regions.filter { middleRow(it, height) in rows }
                    .map { region -> region.alongY { ((it * height - rows.first) / rows.count()).coerceIn(0f, 1f) } },
                core.copyOfRange(rows.first * page.width, (rows.last + 1) * page.width),
            )
        }
    }

    private fun middleRow(region: PageRegion, height: Int) = ((region.box.top + region.box.bottom) / 2 * height).toInt()

    private fun PageRegion.alongY(to: (Float) -> Float) = copy(box = box.alongY(to), letterBox = letterBox?.alongY(to))

    private fun PageBox.alongY(to: (Float) -> Float) = copy(top = to(top), bottom = to(bottom))

    // The row a tile starting at [top] ends before, [shortest] to [longest] below it, leaving [shortest] below it
    private fun cutBelow(page: Raster, top: Int, avoid: List<IntRange>, shortest: Int, longest: Int): Int {
        val width = page.width
        val reach = (top + shortest)..minOf(top + longest, page.height - shortest)
        val spread = page.rows(reach).gray().let { gray ->
            IntArray(reach.count()) { row ->
                var low = 255
                var high = 0
                for (x in 0 until width) {
                    val v = gray[row * width + x]
                    if (v < low) low = v
                    if (v > high) high = v
                }
                high - low
            }
        }
        // Lettering's rows are passed over while the reach has others, so no region is cut in two
        val free = BooleanArray(spread.size) { row -> avoid.none { reach.first + row in it } }
        val open = if (free.any { it }) free else BooleanArray(spread.size) { true }
        val even = spread.indices.filter { open[it] }.minOf { spread[it] } + EVEN
        // Nearest [TILE] widths, or as long as a capped tile may be, so a window takes as few reads as it can
        val target = minOf((TILE * width).toInt(), longest) - shortest
        var best = -1
        var start = -1
        for (row in 0..spread.size) {
            val inRun = row < spread.size && open[row] && spread[row] <= even
            if (inRun && start < 0) start = row
            if (!inRun && start >= 0) {
                val middle = (start + row - 1) / 2
                if (best < 0 || abs(middle - target) < abs(best - target)) best = middle
                start = -1
            }
        }
        return reach.first + best
    }

    /** A strip is taller than this many widths, and no tile is. */
    const val TALL = 2.0

    // Where a cut is wanted, in widths below the last
    private const val TILE = 1.5

    // How far a tile is read past its cuts, in widths, so a line a cut runs through is whole in one read
    private const val OVERLAP = 0.25

    // Grey levels a row may spread more than the evenest row in reach and still count as even, for scan noise
    private const val EVEN = 8
}
