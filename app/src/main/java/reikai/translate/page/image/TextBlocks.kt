package reikai.translate.page.image

/**
 * Text to read as one, a bubble's or a caption's: its box, its own lines' boxes, and the detected [bubble] it is in,
 * null for text the bubble detector found no bubble round. [paper] is the walled light paper the rest sits on, if any.
 */
data class TextBlock(val box: Box, val lines: List<Box>, val bubble: Box? = null, val paper: Paper? = null) {

    /** The paper's box where it is a balloon the detector missed. */
    val balloon: Box? get() = paper?.takeIf { it.isBalloon }?.box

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
            it.grown((0.35f * minOf(it.width, it.height)).toInt() + 4, within = Box(0, 0, width, height))
        }
        val sizes = lines.map { minOf(it.width, it.height) }
        if (lines.size > MAX_LINES_TOGETHER || sizes.max() > 1.4f * sizes.min()) return grown
        return listOf(Box.around(grown))
    }

    private companion object {
        const val MAX_LINES_TOGETHER = 4
    }
}

/**
 * Light paper walled in round text off the detected bubbles: [isBalloon] where it is cut close round its text (an aged
 * page's rectangular balloons), not a white panel or sky a title sits on.
 */
data class Paper(val box: Box, val isBalloon: Boolean)

/**
 * The text detector's lines grouped into what is read as one. The lines inside one detected bubble (a line's middle in
 * it, the smallest bubble holding it) are one block however far apart, as the bubble detector says where a bubble
 * ends. Of the rest, a line goes to the bubble whose paper surrounds it, and within one bubble text more than two
 * glyphs apart is two speakers (a joined bubble's lobes, captions whose frames touch); text on art joins lines up to
 * two glyphs apart, never across dark ink that is not text. The blocks come back by rows of the page top to bottom,
 * right to left within a row, as manga reads.
 */
object TextBlocks {

    /** The page's glyph size: the median of its lines' short sides. */
    fun glyphOf(lines: List<Box>): Int {
        val sizes = lines.map { minOf(it.width, it.height) }.sorted()
        return if (sizes.isEmpty()) DEFAULT_GLYPH else (sizes[(sizes.size - 1) / 2] + sizes[sizes.size / 2]) / 2
    }

    /** A mask of [lines], each filled to its box. */
    fun coreOf(lines: List<Box>, width: Int, height: Int): Mask {
        if (lines.isEmpty()) return Mask.empty(width, height)
        val win = Box.around(lines)
        val core = Mask(width, height, win, BooleanArray(win.area))
        for (line in lines) {
            for (y in line.top until line.bottom) {
                val row = (y - win.top) * win.width - win.left
                core.bits.fill(true, row + line.left, row + line.right)
            }
        }
        return core
    }

    /** The blocks of a page whose grey levels are [gray], whose detected text [lines] and detected [bubbles] are. */
    fun of(gray: IntArray, lines: List<Box>, bubbles: List<Box>, width: Int, height: Int): List<TextBlock> {
        val glyph = glyphOf(lines)
        val owned = lines.groupBy { line ->
            val x = (line.left + line.right) / 2
            val y = (line.top + line.bottom) / 2
            Box.smallestHolding(bubbles, x, y)
        }
        val detected = owned.mapNotNull { (bubble, own) ->
            // A short shout is a glyph or two; anything smaller is a stray mark
            bubble?.takeIf {
                own.sumOf { it.area } >= 0.8f * glyph * glyph
            }?.let { TextBlock(Box.around(own), own, it) }
        }
        val core = coreOf(owned[null].orEmpty(), width, height)
        val (inBubbles, owner) = bubbleGroups(gray, core, glyph)
        // Paper mostly inside a detected bubble's box is that bubble's: a line whose middle fell outside its box. Half is
        // too little: a box round one of a joined bubble's two lobes holds half its paper
        val groups = inBubbles.mapNotNull { (group, paper) ->
            val found = bubbles.firstOrNull { paper.box.shareIn(it) >= MOST }
            blockOf(group, glyph)?.let { if (found != null) it.copy(bubble = found) else it.copy(paper = paper) }
        } +
            artGroups(gray, core, owner, glyph).mapNotNull { blockOf(it, glyph) }
        val band = height / ROW_BANDS.toFloat()
        return (detected + groups)
            .sortedWith(
                compareBy({
                    ((it.box.top + it.box.bottom) / 2 / band).toInt()
                }, { -(it.box.left + it.box.right) }),
            )
    }

    /**
     * Each group as a mask of its own text pixels on their own box, with its paper, and each text pixel's bubble (0 on
     * art).
     */
    private fun bubbleGroups(gray: IntArray, core: Mask, glyph: Int): Pair<List<Pair<Mask, Paper>>, IntArray> {
        val width = core.width
        val height = core.height
        // A bubble is a patch of light paper, walled in, of up to a big caption's size: the page's margins are larger
        val nearText = MaskOps.dilate(core, 5)
        val paper = Mask.page(width, height, BooleanArray(gray.size) { gray[it] > PAPER && !nearText[it] })
        val parts = MaskOps.components(paper, eight = false)
        val root = enclosures(gray, core, nearText, parts)
        val (pixels, boxes) = sums(root, parts)
        val kept = BooleanArray(root.size) {
            pixels[it] > 2 * glyph * glyph &&
                pixels[it] < MAX_BUBBLE_SHARE * width * height
        }
        val bubbles = IntArray(gray.size) { root[parts.label(it)].takeIf { label -> kept[label] } ?: 0 }
        // Every text pixel goes to the nearest bubble paper within a glyph and a half; a line the detector ran across two
        // bubbles is cut where the outline between them falls
        val (near, distance) = MaskOps.nearestLabel(bubbles, width, height)
        val owner = IntArray(gray.size)
        // Each bubble's own text's box, the bubbles in the order their text is met
        val order = mutableListOf<Int>()
        val left = IntArray(parts.parts.size + 1) { width }
        val top = IntArray(parts.parts.size + 1) { height }
        val right = IntArray(parts.parts.size + 1)
        val bottom = IntArray(parts.parts.size + 1)
        core.forEachSet { p ->
            val bubble = near[p]
            if (distance[p] > 1.5f * glyph || bubble == 0) return@forEachSet
            owner[p] = bubble
            if (right[bubble] == 0) order += bubble
            val x = p % width
            val y = p / width
            left[bubble] = minOf(left[bubble], x)
            top[bubble] = minOf(top[bubble], y)
            right[bubble] = maxOf(right[bubble], x + 1)
            bottom[bubble] = maxOf(bottom[bubble], y + 1)
        }
        val groups = mutableListOf<Pair<Mask, Paper>>()
        for (bubble in order) {
            val box = Box(left[bubble], top[bubble], right[bubble], bottom[bubble])
            val mine = Mask.of(width, height, box) { owner[it] == bubble }
            val apart = MaskOps.components(MaskOps.dilate(mine, TWO_GLYPHS * glyph + 1), eight = true)
            val own = (1..apart.parts.size).map { label ->
                Mask.of(width, height, apart.parts[label - 1].box) { mine[it] && apart.label(it) == label }
            }
            // A balloon is judged once, against the text inside it itself: the box round two titles far apart on a white
            // panel would take in most of the panel, and text just outside it (nearest to it all the same) is not its
            val paperBox = boxes[bubble]!!
            val inside = own.map { g -> g.extent()?.takeIf { isRound(paperBox, it, glyph) } }
            val tight = pixels[bubble] <= TIGHT_PAPER * inside.sumOf { it?.area ?: 0 }
            own.forEachIndexed { i, g -> groups += g to Paper(paperBox, tight && inside[i] != null) }
        }
        return groups to owner
    }

    /**
     * Each paper part's enclosure, as the label of one part in it. The text's halo cut from the paper splits a tight
     * balloon where its lines come near its frame; light pixels in that halo, off the lines' own boxes, join the parts
     * they touch. Walls are ink, so they never join across one; a join that leaves the paper loose round its text (a
     * shout breaking through a gap in its frame, opening onto the panel) is undone.
     */
    private fun enclosures(gray: IntArray, core: Mask, nearText: Mask, parts: Components): IntArray {
        val root = IntArray(parts.parts.size + 1) { it }
        fun find(i: Int): Int = if (root[i] == i) i else find(root[i]).also { root[i] = it }
        val width = core.width
        val light = Mask.of(width, core.height, nearText.win) { nearText[it] && gray[it] > PAPER && !core[it] }
        val halo = MaskOps.components(light, eight = false)
        val first = IntArray(halo.parts.size + 1)
        light.forEachSet { p ->
            val h = halo.label(p)
            val x = p % width
            for (q in intArrayOf(if (x > 0) p - 1 else -1, if (x < width - 1) p + 1 else -1, p - width, p + width)) {
                val label = if (q in gray.indices) parts.label(q) else 0
                if (label == 0) continue
                if (first[h] == 0) first[h] = label else root[find(label)] = find(first[h])
            }
        }
        val joined = IntArray(root.size) { find(it) }
        val (pixels, boxes) = sums(joined, parts)
        val members = IntArray(root.size).also { n -> joined.forEach { n[it]++ } }
        val tight = BooleanArray(root.size) { r ->
            members[r] > 1 && boxes[r]!!.let { b -> pixels[r] <= TIGHT_PAPER * textIn(core, b) }
        }
        return IntArray(root.size) { if (tight[joined[it]]) joined[it] else it }
    }

    /** Each enclosure's paper pixels and box, at its label in [root]. */
    private fun sums(root: IntArray, parts: Components): Pair<IntArray, Array<Box?>> {
        val pixels = IntArray(root.size)
        val boxes = arrayOfNulls<Box>(root.size)
        parts.parts.forEachIndexed { i, part ->
            val r = root[i + 1]
            pixels[r] += part.pixels
            boxes[r] = boxes[r]?.union(part.box) ?: part.box
        }
        return pixels to boxes
    }

    private fun textIn(core: Mask, box: Box): Int {
        var n = 0
        for (y in box.top until box.bottom) for (x in box.left until box.right) if (core[x, y]) n++
        return n
    }

    /**
     * Whether [paper] is round [text], within a glyph each way. A balloon is that, and no more than [TIGHT_PAPER] times
     * its text's area besides: a white panel or sky under a title is far larger than the title; a balloon is cut to it.
     */
    private fun isRound(paper: Box, text: Box, glyph: Int): Boolean =
        paper.left - glyph <= text.left && paper.top - glyph <= text.top && paper.right + glyph >= text.right &&
            paper.bottom + glyph >= text.bottom

    private fun artGroups(gray: IntArray, core: Mask, owner: IntArray, glyph: Int): List<Mask> {
        val width = core.width
        val height = core.height
        val rest = Mask.of(width, height, core.win) { core[it] && owner[it] == 0 }
        val nearText = MaskOps.dilate(core, 9)
        val grown = MaskOps.dilate(rest, TWO_GLYPHS * glyph + 1)
        val joined = Mask.of(width, height, grown.win) { grown[it] && !(gray[it] < WALL && !nearText[it]) }
        val parts = MaskOps.components(joined, eight = false)
        return (1..parts.parts.size).map { label ->
            Mask.of(width, height, parts.parts[label - 1].box) { rest[it] && parts.label(it) == label }
        }.filter { !it.isEmpty() }
    }

    private fun blockOf(group: Mask, glyph: Int): TextBlock? {
        val pieces = MaskOps.components(group, eight = true).parts.filter { it.pixels > MIN_LINE_PIXELS }
        // A short shout is a glyph or two; anything smaller is a stray mark
        if (pieces.isEmpty() || pieces.sumOf { it.box.area } < 0.8f * glyph * glyph) return null
        return TextBlock(Box.around(pieces.map { it.box }), pieces.map { it.box })
    }

    /** A detected part this small is a speck, not a line. */
    const val MIN_LINE_PIXELS = 30
    private const val DEFAULT_GLYPH = 20
    private const val ROW_BANDS = 8
    private const val PAPER = 200
    private const val WALL = 100

    // A k-wide kernel joins gaps under k, so text up to two glyphs apart takes one past twice the glyph: at exactly twice
    // it, a gap of two glyphs (an old page's widely spaced columns) stayed one pixel short
    private const val TWO_GLYPHS = 2

    // A balloon's paper against its text's box: room round the text, never a panel's worth
    private const val TIGHT_PAPER = 4
    private const val MOST = 0.8
    private const val MAX_BUBBLE_SHARE = 0.3f
}
