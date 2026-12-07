package reikai.translate.page.image

/** Text to read as one, a bubble's or a caption's: its box and its own lines' boxes. */
data class TextBlock(val box: Box, val lines: List<Box>) {

    /**
     * The crops manga-ocr reads, in reading order, each line grown past the detector's core to the whole glyph. Lines
     * of one size are one crop; lines of different sizes (a title beside a name) or more than four (manga-ocr cuts a
     * long passage short) go a line at a time.
     */
    fun crops(width: Int, height: Int): List<Box> {
        if (lines.isEmpty()) return emptyList()
        val vertical = lines.count { it.height > 1.5f * it.width } >= lines.size / 2f
        // Japanese columns run right to left
        val grown = (if (vertical) lines.sortedBy { -it.left } else lines.sortedBy { it.top }).map {
            val pad = (0.35f * minOf(it.width, it.height)).toInt() + 4
            Box(
                (it.left - pad).coerceAtLeast(0),
                (it.top - pad).coerceAtLeast(0),
                (it.right + pad).coerceAtMost(width),
                (it.bottom + pad).coerceAtMost(height),
            )
        }
        val sizes = lines.map { minOf(it.width, it.height) }
        if (lines.size > MAX_LINES_TOGETHER || sizes.max() > 1.4f * sizes.min()) return grown
        return listOf(
            Box(
                grown.minOf {
                    it.left
                },
                grown.minOf { it.top },
                grown.maxOf { it.right },
                grown.maxOf { it.bottom },
            ),
        )
    }

    private companion object {
        const val MAX_LINES_TOGETHER = 4
    }
}

/**
 * The text detector's lines grouped into what is read as one. A line goes to the bubble whose paper surrounds it,
 * and within one bubble text more than two glyphs apart is two speakers (a joined bubble's lobes, captions whose
 * frames touch), so two bubbles the detector ran into one line come apart and a widely spaced caption stays whole.
 * Text on art, in no bubble, joins lines up to two glyphs apart, never across dark ink that is not text. The
 * blocks come back by rows of the page top to bottom, right to left within a row, as manga reads.
 */
object TextBlocks {

    /** The page's glyph size: the median of its lines' short sides. */
    fun glyphOf(lines: List<Box>): Int {
        val sizes = lines.map { minOf(it.width, it.height) }.sorted()
        return if (sizes.isEmpty()) DEFAULT_GLYPH else (sizes[(sizes.size - 1) / 2] + sizes[sizes.size / 2]) / 2
    }

    /** A mask of [lines], each filled to its box. */
    fun coreOf(lines: List<Box>, width: Int, height: Int): BooleanArray {
        val core = BooleanArray(width * height)
        for (line in lines) {
            for (y in line.top until line.bottom) core.fill(true, y * width + line.left, y * width + line.right)
        }
        return core
    }

    /** The blocks of a page whose grey levels are [gray] and whose detected text [lines] are. */
    fun of(gray: IntArray, lines: List<Box>, width: Int, height: Int): List<TextBlock> {
        val glyph = glyphOf(lines)
        val core = coreOf(lines, width, height)
        val (inBubbles, owner) = bubbleGroups(gray, core, width, height, glyph)
        val groups = inBubbles + artGroups(gray, core, owner, width, height, glyph)
        val band = height / ROW_BANDS.toFloat()
        return groups.mapNotNull { blockOf(it, width, height, glyph) }
            .sortedWith(
                compareBy({
                    ((it.box.top + it.box.bottom) / 2 / band).toInt()
                }, { -(it.box.left + it.box.right) }),
            )
    }

    /** Each group as a mask of its own text pixels, and each text pixel's bubble (0 for text on art). */
    private fun bubbleGroups(
        gray: IntArray,
        core: BooleanArray,
        width: Int,
        height: Int,
        glyph: Int,
    ): Pair<List<BooleanArray>, IntArray> {
        // A bubble is a patch of light paper, walled in, of up to a big caption's size: the page's margins are larger
        val nearText = MaskOps.dilate(core, width, height, 5)
        val paper = BooleanArray(gray.size) { gray[it] > PAPER && !nearText[it] }
        val parts = MaskOps.components(paper, width, height, eight = false)
        val kept = BooleanArray(parts.parts.size + 1)
        parts.parts.forEachIndexed { i, part ->
            kept[i + 1] = part.pixels > 2 * glyph * glyph && part.pixels < MAX_BUBBLE_SHARE * width * height
        }
        val bubbles = IntArray(gray.size) { parts.labels[it].takeIf { label -> kept[label] } ?: 0 }
        // Every text pixel goes to the nearest bubble paper within a glyph and a half; a line the detector ran across two
        // bubbles is cut where the outline between them falls
        val (near, distance) = MaskOps.nearestLabel(bubbles, width, height)
        val owner = IntArray(gray.size) { if (core[it] && distance[it] <= 1.5f * glyph) near[it] else 0 }
        val groups = mutableListOf<BooleanArray>()
        for (bubble in owner.filter { it != 0 }.distinct()) {
            val mine = BooleanArray(gray.size) { owner[it] == bubble }
            val apart = MaskOps.components(MaskOps.dilate(mine, width, height, 2 * glyph), width, height, eight = true)
            for (label in 1..apart.parts.size) {
                groups +=
                    BooleanArray(gray.size) { mine[it] && apart.labels[it] == label }
            }
        }
        return groups to owner
    }

    private fun artGroups(
        gray: IntArray,
        core: BooleanArray,
        owner: IntArray,
        width: Int,
        height: Int,
        glyph: Int,
    ): List<BooleanArray> {
        val rest = BooleanArray(gray.size) { core[it] && owner[it] == 0 }
        val nearText = MaskOps.dilate(core, width, height, 9)
        val grown = MaskOps.dilate(rest, width, height, 2 * glyph)
        val joined = BooleanArray(gray.size) { grown[it] && !(gray[it] < WALL && !nearText[it]) }
        val parts = MaskOps.components(joined, width, height, eight = false)
        return (1..parts.parts.size).map { label -> BooleanArray(gray.size) { rest[it] && parts.labels[it] == label } }
            .filter { group -> group.any { it } }
    }

    private fun blockOf(group: BooleanArray, width: Int, height: Int, glyph: Int): TextBlock? {
        val pieces = MaskOps.components(group, width, height, eight = true).parts.filter { it.pixels > MIN_LINE_PIXELS }
        // A short shout is a glyph or two; anything smaller is a stray mark
        if (pieces.isEmpty() || pieces.sumOf { it.box.area } < 0.8f * glyph * glyph) return null
        val box = Box(
            pieces.minOf { it.box.left },
            pieces.minOf { it.box.top },
            pieces.maxOf { it.box.right },
            pieces.maxOf { it.box.bottom },
        )
        return TextBlock(box, pieces.map { it.box })
    }

    /** A detected part this small is a speck, not a line. */
    const val MIN_LINE_PIXELS = 30
    private const val DEFAULT_GLYPH = 20
    private const val ROW_BANDS = 8
    private const val PAPER = 200
    private const val WALL = 100
    private const val MAX_BUBBLE_SHARE = 0.3f
}
