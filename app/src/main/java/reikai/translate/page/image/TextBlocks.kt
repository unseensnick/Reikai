package reikai.translate.page.image

/** Text to read as one, a bubble's or a caption's: its box and its own lines' boxes. */
data class TextBlock(val box: Box, val lines: List<Box>)

/**
 * The text detector's lines grouped into what is read as one. A line goes to the bubble whose paper surrounds it,
 * and within one bubble text more than two glyphs apart is two speakers (a joined bubble's lobes, captions whose
 * frames touch), so two bubbles the detector ran into one line come apart and a widely spaced caption stays whole.
 * Text on art, in no bubble, joins lines up to two glyphs apart, never across dark ink that is not text. The
 * blocks come back by rows of the page top to bottom, right to left within a row, as manga reads.
 */
object TextBlocks {

    fun of(gray: IntArray, core: BooleanArray, width: Int, height: Int): List<TextBlock> {
        val lines = MaskOps.components(core, width, height, eight = true).parts.filter { it.pixels > MIN_LINE_PIXELS }
        val sizes = lines.map { minOf(it.box.width, it.box.height) }.sorted()
        val glyph = sizes.getOrElse(sizes.size / 2) { DEFAULT_GLYPH }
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

    private const val MIN_LINE_PIXELS = 30
    private const val DEFAULT_GLYPH = 20
    private const val ROW_BANDS = 8
    private const val PAPER = 200
    private const val WALL = 100
    private const val MAX_BUBBLE_SHARE = 0.3f
}
