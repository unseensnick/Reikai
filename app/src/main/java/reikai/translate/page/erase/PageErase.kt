package reikai.translate.page.erase

import reikai.translate.page.image.Box
import reikai.translate.page.image.Components
import reikai.translate.page.image.Contours
import reikai.translate.page.image.Lines
import reikai.translate.page.image.MaskOps
import reikai.translate.page.image.Point
import reikai.translate.page.image.ShapeOps
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.round

/**
 * A region of lettering the erase cleans: [box] and [letterBox] in thousandths of the page, as the readers give them;
 * [lettered] for original text whose English is already lettered beside it, where only the glyphs go.
 */
data class EraseRegion(
    val box: Box,
    val original: String,
    val lettering: String,
    val letterBox: Box? = null,
    val lettered: Boolean = false,
)

/** Cuts a shape out of the page: around [box], or from [point] on it when one is given (the box is then unused). */
fun interface Segmenter {
    fun cut(box: Box, point: Point?): BooleanArray
}

/** What the erase found: the pixels to fill, each bubble's label, the lines kept, and where the lettering goes. */
class Erased(val erase: BooleanArray, val labels: IntArray, val keptLines: BooleanArray, val letters: List<Letter>)

/**
 * Erases a page's lettering and nothing else: no outline is redrawn and no art repainted. The spike's rules, ported
 * whole. Inside a bubble SAM cuts out, everything that is not paper goes, kept inside the
 * outline, while ink joined to the outline that is not text (a joined bubble's dividing line) stays. A caption on art
 * loses its box and the detected lines mostly inside it, never a panel border or a kept outline. On a raw page every
 * detected line near a region goes too. The rules and their reasons: `docs/dev/subsystems/manga-page-translation.md`.
 */
class PageErase(
    private val gray: IntArray,
    /** The text detector's mask at the page's size, before it is grown to the strokes. */
    private val core: BooleanArray,
    private val width: Int,
    private val height: Int,
    private val raw: Boolean,
    private val sam: Segmenter,
) {
    private val size = width * height
    private val lines = MaskOps.components(core, width, height, eight = true)
    private val pageGlyph = lines.parts.map { minOf(it.box.width, it.box.height) }.median()?.toInt() ?: 15

    // Lines within two glyphs of each other: a bubble's columns, a caption's lines
    private val blocks = MaskOps.components(MaskOps.dilate(core, width, height, 2 * pageGlyph), width, height, true)

    // The map marks line cores; grown to the strokes
    private val area = MaskOps.dilate(core, width, height, 15)
    private val standsOut by lazy {
        val median = ShapeOps.median(gray, width, height, 31)
        BooleanArray(size) { abs(gray[it] - median[it]) > 25 }
    }
    private val borders = borders()
    private val nearText5 by lazy { MaskOps.dilate(area, width, height, 5) }
    private val nearText7 by lazy { MaskOps.dilate(core, width, height, 7) }
    private val nearText15 by lazy { MaskOps.dilate(area, width, height, 15) }
    private val ink by lazy { MaskOps.components(BooleanArray(size) { gray[it] < 110 }, width, height, eight = true) }

    private val keptLines = BooleanArray(size)
    private val bubbleWiped = BooleanArray(size)
    private val captionErased = BooleanArray(size)
    private val erase = BooleanArray(size)
    private val outlineInk = BooleanArray(size)
    private val innerAll = BooleanArray(size)
    private val labels = IntArray(size)
    private val letters = mutableListOf<Letter>()

    /** A region as the erase works on it: its boxes change as its text is found. */
    private class Region(source: EraseRegion) {
        var box = source.box
        var letterBox = source.letterBox
        val lettering = source.lettering
        val lettered = source.lettered
    }

    fun run(input: List<EraseRegion>): Erased {
        val regions = filtered(input).map(::Region)
        for (r in regions) {
            if (r.lettering.isBlank()) continue
            if (r.lettered) glyphsOnly(r) else cleaned(r, regions)
        }
        if (raw) sweep(regions)
        // A line one bubble kept stays even where a neighbour bubble's wipe covers it; a caption keeps its own rules
        for (i in 0 until size) if (keptLines[i] && bubbleWiped[i] && !captionErased[i]) erase[i] = false
        // LaMa darkens the page edge it is given
        for (i in 0 until size) {
            val x = i % width
            val y = i / width
            if (x < EDGE || y < EDGE || x >= width - EDGE || y >= height - EDGE) erase[i] = false
        }
        return Erased(erase, labels, keptLines, Letters.arranged(letters, lines))
    }

    // Original text whose English is already lettered beside it: only the glyphs go, as SAM cuts them from the box,
    // so the art between them stays and the scanlator's English is kept rather than lettered again
    private fun glyphsOnly(r: Region) {
        val b = px(r.box)
        val box = Box(maxOf(0, b.left), maxOf(0, b.top), minOf(width - 1, b.right), minOf(height - 1, b.bottom))
        val glyphs = sam.cut(box, null)
        val inBox = BooleanArray(size)
        forEachIn(box) { if (glyphs[it]) inBox[it] = true }
        MaskOps.dilate(inBox, width, height, 7).forEachIndexed { i, v -> if (v) erase[i] = true }
    }

    private fun cleaned(r: Region, regions: List<Region>) {
        val b = px(r.box)
        var t = Box(maxOf(0, b.left), maxOf(0, b.top), minOf(width - 1, b.right), minOf(height - 1, b.bottom))
        // A model's box can run far past its text: when the lines in it fill under half of it, it shrinks to them
        var inBox = (1..lines.parts.size).filter { count(t) { i -> lines.labels[i] == it } > 0.5 * pixels(it) }
        if (inBox.size > 1 && raw) {
            // On a raw page only the main block counts: a sign under a bubble the box takes in is other text
            val block = inBox.map(::mainBlock)
            val main = block.distinct().sorted().maxBy { m ->
                inBox.zip(block).filter { it.second == m }.sumOf { pixels(it.first) }
            }
            inBox = inBox.zip(block).filter { it.second == main }.map { it.first }
        }
        // The original's glyph size (the detector marks about three quarters of a glyph), the lettering's guide
        val glyph = inBox.map { minOf(line(it).width, line(it).height) }.median()?.let { 1.3 * it } ?: 0.0
        var s = t
        val modelArea = t.area
        if (inBox.isNotEmpty()) {
            val text = Box(
                inBox.minOf { line(it).left },
                inBox.minOf { line(it).top },
                inBox.maxOf { line(it).right },
                inBox.maxOf { line(it).bottom },
            )
            if (text.area < 0.5 * t.area) {
                t = Box(
                    maxOf(t.left, text.left - 12),
                    maxOf(t.top, text.top - 12),
                    minOf(t.right, text.right + 12),
                    minOf(t.bottom, text.bottom + 12),
                )
                // Blank paper is still looked for a little around the text, within the model's box
                s =
                    Box(
                        maxOf(s.left, t.left - 40),
                        maxOf(s.top, t.top - 40),
                        minOf(s.right, t.right + 40),
                        minOf(
                            s.bottom,
                            t.bottom + 40,
                        ),
                    )
                r.box = thousandths(t)
            }
        }
        // A box holding none of its text (beside the column) starts from the lines a glyph or so from its edge
        var own = linesIn(t)
        val seeded = own.isEmpty()
        if (seeded) own = (1..lines.parts.size).filter { edgeGap(line(it), t) <= maxOf(12.0, 1.5 * pageGlyph) }.toSet()
        if (raw && own.isNotEmpty()) {
            val (grown, moved) = grownToItsText(r, regions, own, seeded, t, modelArea)
            t = grown
            if (moved) {
                s =
                    Box(minOf(s.left, t.left), minOf(s.top, t.top), maxOf(s.right, t.right), maxOf(s.bottom, t.bottom))
            }
        }
        // A close-up's lettering box that barely meets its region boxed something else (a sign beside a bubble)
        r.letterBox?.let { lb ->
            val l = px(lb)
            val inter = maxOf(0, minOf(l.right, t.right) - maxOf(l.left, t.left)) *
                maxOf(0, minOf(l.bottom, t.bottom) - maxOf(l.top, t.top))
            if (inter < 0.3 * maxOf(1, l.area)) r.letterBox = null
        }
        shapeOf(r, t, s, glyph)
    }

    /** A raw page's box grown to its text: its own lines and their neighbours closer than a glyph and a half. */
    private fun grownToItsText(
        r: Region,
        regions: List<Region>,
        start: Set<Int>,
        seeded: Boolean,
        box: Box,
        modelArea: Int,
    ): Pair<Box, Boolean> {
        val own = start.toMutableSet()
        // A glyph's own strokes are not an outline
        val nearText = nearText7
        val reach = maxOf(12, (1.5 * own.map { minOf(line(it).width, line(it).height) }.median()!!).toInt())
        var grew = true
        while (grew) {
            grew = false
            for (j in 1..lines.parts.size) {
                if (j in own) continue
                if (own.toList().any { i -> joins(i, j, reach, nearText) }) {
                    own += j
                    grew = true
                }
            }
        }
        // Nor over another region's text: only the part of a line outside the other regions' boxes counts
        val others = regions.filter { it !== r && it.lettering.isNotBlank() }.map { px(it.box) }
        var mine = BooleanArray(size) { lines.labels[it] in own }
        others.forEach { o -> forEachIn(o) { mine[it] = false } }
        if (mine.none { it }) mine = BooleanArray(size) { lines.labels[it] in own }
        val extent = extentOf(mine)!!
        var t = box
        // The box was beside its text: the text's own extent replaces it
        val text = Box(extent.left - 6, extent.top - 6, extent.right - 1 + 7, extent.bottom - 1 + 7)
        if (seeded) t = text
        val union =
            Box(
                minOf(t.left, text.left),
                minOf(t.top, text.top),
                maxOf(t.right, text.right),
                maxOf(t.bottom, text.bottom),
            )
        val onto = others.any { o ->
            maxOf(0, minOf(union.right, o.right) - maxOf(union.left, o.left)) *
                maxOf(0, minOf(union.bottom, o.bottom) - maxOf(union.top, o.top)) > 0.3 * maxOf(1, o.area)
        }
        // The lines the box already holds part of are its own text, so reaching the rest of them is never too far: a
        // box over only a column's foot, kept short of it, has its bubble judged without its text, as art
        val held = (listOf(t) + start.map(::line)).let { b ->
            Box(b.minOf { it.left }, b.minOf { it.top }, b.maxOf { it.right }, b.maxOf { it.bottom })
        }
        if (onto || union.area > 2 * maxOf(modelArea, held.area)) return t to false
        t =
            Box(
                maxOf(0, union.left),
                maxOf(0, union.top),
                minOf(width - 1, union.right),
                minOf(height - 1, union.bottom),
            )
        r.box = thousandths(t)
        return t to true
    }

    private fun joins(i: Int, j: Int, reach: Int, nearText: BooleanArray): Boolean {
        val a = line(i)
        val b = line(j)
        val dx = maxOf(0, maxOf(a.left, b.left) - minOf(a.right, b.right))
        val dy = maxOf(0, maxOf(a.top, b.top) - minOf(a.bottom, b.bottom))
        return dx <= reach && dy <= reach && !crosses(a, b, nearText)
    }

    // Whether the way between two lines' centres crosses dark ink that is not text: another bubble's outline
    private fun crosses(a: Box, b: Box, nearText: BooleanArray): Boolean {
        val ax = a.left + a.width / 2
        val ay = a.top + a.height / 2
        val bx = b.left + b.width / 2
        val by = b.top + b.height / 2
        val n = maxOf(abs(bx - ax), abs(by - ay)) + 1
        val dark = (0 until n).count { k ->
            val at = linspace(ay, by, n, k) * width + linspace(ax, bx, n, k)
            gray[at] < 80 && !nearText[at]
        }
        return dark > 2
    }

    // SAM is told "this box, and this blank paper inside it", so it returns the bubble rather than the text block
    private fun shapeOf(r: Region, t: Box, s: Box, glyph: Double) {
        val px = Math.floorDiv(t.width, 6)
        val py = Math.floorDiv(t.height, 6)
        val grown = Box(
            maxOf(0, t.left - px),
            maxOf(0, t.top - py),
            minOf(width - 1, t.right + px),
            minOf(
                height - 1,
                t.bottom + py,
            ),
        )
        // A bubble's paper is the bright part of its own box, grey or white
        val searched = mutableListOf<Int>()
        forEachIn(s) { searched += gray[it] }
        val paperLevel = ShapeOps.percentile(searched.toIntArray(), 90.0) - 25
        var blank = BooleanArray(size)
        // A thin grey frame is a wall too
        forEachIn(s) { blank[it] = gray[it] > paperLevel && !nearText5[it] && gray[it] >= paperLevel - 40 }
        // Only the paper walled in with the text: past a caption box's frame lies the panel's open white
        val parts = MaskOps.components(blank, width, height, eight = false)
        if (parts.parts.size > 1) {
            val inner = IntArray(parts.parts.size + 1)
            forEachIn(t) { inner[parts.labels[it]]++ }
            inner[0] = 0
            if (inner.max() > 0) {
                val best = inner.indices.first { inner[it] == inner.max() }
                blank = parts.maskOf(best)
            }
        }
        val dist = ShapeOps.distance(blank, width, height, 5)
        val far = dist.indices.maxBy { dist[it] }.takeIf { dist[it] > 2 }
        val point = far?.let { Point(it % width, it / width) }
        // Ink lines and text: a caption across the outline closes the gap it made
        val walls = BooleanArray(size) { gray[it] < minOf(110.0, paperLevel - 60) || area[it] }
        val ownText = BooleanArray(size)
        forEachIn(t) { if (area[it]) ownText[it] = true }
        val known = labels[(t.top + t.bottom) / 2 * width + (t.left + t.right) / 2]
        var mask = when {
            known != 0 -> BooleanArray(size) { labels[it] == known }
            point != null -> piece(sam.cut(grown, point), point, walls, ownText)
            else -> BooleanArray(size)
        }
        // The point gave nothing bubble-sized: fall back to the box, unless the paper spans the box (a box drawn round
        // a caption's frame holds a little more than the paper, and SAM's shape from the box spills past the frame)
        val extent = extentOf(mask) ?: Box(0, 0, 1, 1)
        val span = (extent.width - 1) * (extent.height - 1)
        val count = mask.count { it }
        val spans = span >= 0.85 * t.area && count >= 0.7 * span
        if (known == 0 && count < t.area && !spans) mask = sam.cut(grown, null)
        val (contours, contourParts) = Contours.outer(mask, width, height)
        // OpenCV lists contours last found first, so of two the same size the later one wins, as there
        val largest = contours.withIndex().maxWithOrNull(compareBy({ it.value.area }, { it.index }))?.value
        val solid = largest?.let { Contours.fill(it, contourParts, width, height) } ?: BooleanArray(size)
        val bg = ShapeOps.erode(solid, width, height, 7).let { cut ->
            (0 until size).filter { cut[it] && !area[it] }.map { gray[it] }.median()
        } ?: 255.0
        val darkOut = MaskOps.dilate(BooleanArray(size) { gray[it] < 110 && !solid[it] }, width, height, 7)
        val rim = largest?.points.orEmpty()
        val outlined = if (rim.isEmpty()) 0.0 else rim.count { darkOut[it.y * width + it.x] } / rim.size.toDouble()
        // A shape an outline mostly closes takes its own lines before it is judged, or SAM's notch under them would fail
        // it as a bubble; open paper takes them only once it is one, or a word on the bare page would make it one
        val early = if (outlined > 0.5) ownLines(t, solid, bg) else null
        val inner = ShapeOps.erode(solid, width, height, 7)
        val paper = (0 until size).filter { inner[it] && !area[it] }.map { gray[it] }
        val ownCount = ownText.count { it }
        val inside = (0 until size).count { ownText[it] && solid[it] } / maxOf(1, ownCount).toDouble()
        val innerCount = inner.count { it }
        val paperFrac = if (paper.isEmpty()) 0.0 else paper.count { abs(it - bg) < 30 } / paper.size.toDouble()
        var isBubble = inside > 0.6 && innerCount > t.area * 0.8 && innerCount < QUARTER * size &&
            paper.isNotEmpty() && paperFrac > 0.85
        // Or a shape mostly paper and closed by a dark outline: a box can run past a narrow bubble, and a bubble's
        // paper can shade, but an outline all round is a bubble's
        if (!isBubble && inside > 0.6 && innerCount > 0 && innerCount < QUARTER * size && paper.isNotEmpty() &&
            paperFrac > 0.9
        ) {
            isBubble = outlined > 0.8 && innerCount > 1.5 * maxOf(1, ownCount)
        }
        if (isBubble) {
            val strokes = early ?: ownLines(t, solid, bg)
            for (p in 0 until size) if (strokes[p]) erase[p] = true
            wiped(r, t, solid, if (early != null) inner else ShapeOps.erode(solid, width, height, 7), bg, glyph)
        } else {
            captioned(r, t, glyph)
        }
    }

    // A line of the region's own text on the shape's paper joins the shape, with the paper around it, even where SAM's
    // shape left a notch under it; the strokes returned are erased, if the shape is a bubble, whichever part of a joined
    // bubble they lie nearest, or their edges go to LaMa as art and come back as a ghost
    private fun ownLines(t: Box, solid: BooleanArray, bg: Double): BooleanArray {
        val strokes = BooleanArray(size)
        val found = sortedSetOf<Int>()
        forEachIn(t) { if (core[it]) found += lines.labels[it] }
        for (i in found) {
            if (i == 0) continue
            val pixels = lines.pixelsOf(i)
            var inBox = 0
            forEachIn(t) { if (lines.labels[it] == i) inBox++ }
            if (inBox < 0.8 * pixels.size || pixels.count { solid[it] } > 0.95 * pixels.size) continue
            val line = lines.maskOf(i)
            val k = maxOf(5, (minOf(line(i).width, line(i).height) * 0.35).toInt() or 1)
            val grown = MaskOps.dilate(line, width, height, k)
            val around = MaskOps.dilate(line, width, height, k + 12)
            val ring = BooleanArray(size) { around[it] && !grown[it] && !area[it] }
            val ringCount = ring.count { it }
            if (ringCount == 0 ||
                (0 until size).count { ring[it] && abs(gray[it] - bg) < 30 } <= 0.85 * ringCount
            ) {
                continue
            }
            val near = MaskOps.dilate(line, width, height, k + 6)
            for (p in 0 until size) {
                if (grown[p] || ring[p]) solid[p] = true
                if (grown[p] || (near[p] && abs(gray[p] - bg) > 12)) strokes[p] = true
            }
        }
        return strokes
    }

    // The paper inside SAM's shape that the point reaches without crossing a wall, holes filled
    private fun piece(m: BooleanArray, point: Point, walls: BooleanArray, ownText: BooleanArray): BooleanArray {
        if (m.none { it }) return m
        val reach = MaskOps.components(BooleanArray(size) { m[it] && !walls[it] }, width, height, eight = false)
        val k = reach.labels[point.y * width + point.x]
        if (k == 0) return BooleanArray(size)
        var part = reach.maskOf(k)
        // A gap where an outline meets a panel border lets the paper run out into the panel: a path a few pixels wide
        // is a leak, cut when that drops a large share and the cut shape still holds the region's own text
        val body = BooleanArray(size) { part[it] || (area[it] && m[it]) }
        val eroded = MaskOps.components(ShapeOps.erode(body, width, height, 7), width, height, eight = false)
        val at = eroded.labels[point.y * width + point.x]
        if (eroded.parts.size > 1 && at != 0) {
            val core = MaskOps.dilate(eroded.maskOf(at), width, height, 7)
            val cut = BooleanArray(size) { core[it] && part[it] }
            val filled = filledWithin(cut, m)
            val ownCount = ownText.count { it }
            val held = if (ownCount ==
                0
            ) {
                0.0
            } else {
                (0 until size).count { ownText[it] && filled[it] } / ownCount.toDouble()
            }
            if (cut.count { it } < 0.7 * part.count { it } && held > 0.6) part = cut
        }
        return filledWithin(part, m)
    }

    // Text pressed against the outline leaves a notch, not a hole: closed, but only within SAM's own shape
    private fun filledWithin(part: BooleanArray, m: BooleanArray): BooleanArray {
        val closed = ShapeOps.closeEllipse(part, width, height, 41)
        return ShapeOps.fillHoles(BooleanArray(size) { closed[it] && m[it] }, width, height)
    }

    // Everything that is not paper inside the bubble is lettering
    private fun wiped(r: Region, t: Box, solid: BooleanArray, inner: BooleanArray, bg: Double, glyph: Double) {
        val shrunk = ShapeOps.erode(solid, width, height, 3)
        val mark = BooleanArray(size) { shrunk[it] && (abs(gray[it] - bg) > 12 || area[it]) }
        // The artist's lines inside the shape (a joined bubble's dividing line) join its outline outside the shape;
        // lettering does not, and where it touches the outline the text detector has it
        val around = MaskOps.dilate(solid, width, height, 9)
        val touching = BooleanArray(ink.parts.size + 1)
        for (i in 0 until size) if (around[i] && !solid[i] && ink.labels[i] > 0) touching[ink.labels[i]] = true
        var kept = BooleanArray(size) { touching[ink.labels[it]] && ink.labels[it] > 0 && !nearText5[it] }
        // Of that ink only what runs along the bubble's edge is outline, plus long pieces inside (a dividing line);
        // a short squiggle joined to the outline is lettering that touched it
        val edgeBand = MaskOps.dilate(solid, width, height, 13)
        val edge = BooleanArray(size) { edgeBand[it] && !shrunk[it] }
        val pieces = MaskOps.components(BooleanArray(size) { kept[it] && !edge[it] }, width, height, eight = true)
        val diagonal = extentOf(solid)?.let { hypot(it.width.toDouble(), it.height.toDouble()) } ?: 0.0
        val long = (1..pieces.parts.size).filter {
            pieces.parts[it - 1].box.let { b -> hypot(b.width.toDouble(), b.height.toDouble()) } > 0.15 * diagonal
        }.toSet()
        kept = BooleanArray(size) { (kept[it] && edge[it]) || pieces.labels[it] in long }
        val lobes = lobes(solid)
        if (lobes != null) {
            // A joined bubble's dividing line runs on behind lettering, where the detector's area hid it: each long
            // piece is followed past its ends along its own curve, and the dark ink on that path is kept
            for (i in long.sorted()) followed(pieces, i, solid, lobes.seam, kept)
        }
        val wipe = BooleanArray(size) { mark[it] && !kept[it] }
        if (lobes != null) {
            // A joined bubble can hold lettering the model never listed: only the lobes this region's boxes fall in
            // are wiped, so another lobe keeps what it says
            var o = t
            r.letterBox?.let { lb ->
                val l = px(lb)
                o = Box(minOf(o.left, l.left), minOf(o.top, l.top), maxOf(o.right, l.right), maxOf(o.bottom, l.bottom))
            }
            val got = IntArray(lobes.count + 1)
            forEachIn(o) { if (solid[it]) got[lobes.nearest[it]]++ }
            val total = got.sum()
            val parts = (1..lobes.count).filter { got[it] > 0.2 * total }.toSet()
            for (i in 0 until size) if (lobes.nearest[i] !in parts) wipe[i] = false
        }
        for (i in 0 until size) if (kept[i]) keptLines[i] = true
        // The outline is protected above, so the wipe may reach it
        val reached = MaskOps.dilate(wipe, width, height, 3)
        for (i in 0 until size) {
            if (reached[i] && shrunk[i] && !kept[i]) {
                erase[i] = true
                bubbleWiped[i] = true
            }
        }
        val shared = (0 until size).filter { inner[it] }.map { labels[it] }
        val previous = shared.groupingBy { it }.eachCount().let { counts ->
            if (shared.none { it != 0 }) 0 else counts.entries.sortedBy { it.key }.maxBy { it.value }.key
        }
        val bubble = if (previous != 0 && shared.count { it == previous } > 0.5 * shared.size) {
            previous
        } else {
            labels.max() + 1
        }
        for (i in 0 until size) {
            if (solid[i] && labels[i] == 0) labels[i] = bubble
            if (inner[i]) innerAll[i] = true
        }
        // The outline's ink in a thin band just outside the shape: a caption lettered across the outline erases its
        // box, and would take that stretch of outline with it
        val band = ShapeOps.dilateEllipse(solid, width, height, OUTLINE_BAND)
        for (i in 0 until size) if (band[i] && !solid[i] && gray[i] < bg - 60) outlineInk[i] = true
        var sx = 0.0
        var sy = 0.0
        var n = 0
        forEachIn(t) {
            if (wipe[it]) {
                sx += it % width
                sy += it / width
                n++
            }
        }
        val cx = if (n > 0) sx / n else (t.left + t.right) / 2.0
        val cy = if (n > 0) sy / n else (t.top + t.bottom) / 2.0
        val lobe = lobes?.nearest?.get(minOf(height - 1, cy.toInt()) * width + minOf(width - 1, cx.toInt())) ?: 0
        letters += Letter(r.lettering, t, cx, cy, bubble, lobe, glyph)
    }

    /** A joined bubble's round parts: each pixel's nearest core, and the seam where two parts meet. */
    private class Lobes(val count: Int, val nearest: IntArray, val seam: BooleanArray)

    // A wide neck joins the parts' cores at half depth, so the depth rises until the shape splits into parts of a
    // real size, or stays one part
    private fun lobes(solid: BooleanArray): Lobes? {
        val depth = ShapeOps.distance(solid, width, height, 5)
        val deepest = depth.max()
        for (share in floatArrayOf(0.5f, 0.6f, 0.7f)) {
            val cores = MaskOps.components(
                BooleanArray(size) {
                    depth[it] > share * deepest
                },
                width,
                height,
                eight = true,
            )
            val sizes = cores.parts.map { it.pixels }
            if (cores.parts.size < 2 || sizes.min() <= 0.1 * sizes.max()) continue
            val maps = (1..cores.parts.size).map { k ->
                ShapeOps.distance(BooleanArray(size) { cores.labels[it] != k }, width, height, 5)
            }
            val nearest = IntArray(size) { i -> maps.indices.minBy { maps[it][i] } + 1 }
            val boundary = BooleanArray(size) { i ->
                val x = i % width
                val y = i / width
                var differs = false
                for (dy in -1..1) {
                    for (dx in -1..1) {
                        val nx = x + dx
                        val ny = y + dy
                        if (nx in 0 until width && ny in 0 until height &&
                            nearest[ny * width + nx] != nearest[i]
                        ) {
                            differs = true
                        }
                    }
                }
                differs
            }
            return Lobes(cores.parts.size, nearest, MaskOps.dilate(boundary, width, height, 9))
        }
        return null
    }

    private fun followed(pieces: Components, i: Int, solid: BooleanArray, seam: BooleanArray, kept: BooleanArray) {
        val xs = mutableListOf<Int>()
        val ys = mutableListOf<Int>()
        for (p in 0 until size) {
            if (pieces.labels[p] == i) {
                xs += p % width
                ys += p / width
            }
        }
        val tall = ys.max() - ys.min() >= xs.max() - xs.min()
        val along = if (tall) ys else xs
        val across = if (tall) xs else ys
        val run = along.max() - along.min()
        if (run < 20) return
        val fit = quadratic(along, across)
        val reach = (0.5 * run).toInt()
        val path = BooleanArray(size)
        val points = (
            maxOf(
                0,
                along.min() - reach,
            ) until minOf(if (tall) height else width, along.max() + reach)
            ).map { a ->
            val b = round(fit[0] * a * a + fit[1] * a + fit[2]).toInt()
            if (tall) Point(b, a) else Point(a, b)
        }
        points.zipWithNext().forEach { (p, q) ->
            Lines.draw(path, width, height, reikai.translate.page.image.Segment(p.x, p.y, q.x, q.y), thickness = 5)
        }
        for (p in 0 until size) if (path[p] && gray[p] < 110 && solid[p] && seam[p]) kept[p] = true
    }

    // The original's box, grown a little for the lettering's outline, all of it goes, with the box around all the
    // lettering the close-up read gave, since a scanlator's English often runs well past the original column
    private fun captioned(r: Region, t: Box, glyph: Double) {
        var e = t
        r.letterBox?.let { lb ->
            val l = px(lb)
            e = Box(minOf(e.left, l.left), minOf(e.top, l.top), maxOf(e.right, l.right), maxOf(e.bottom, l.bottom))
        }
        val px = maxOf(6, Math.floorDiv(e.width, 12))
        val py = maxOf(6, Math.floorDiv(e.height, 12))
        val m = BooleanArray(size)
        forEachIn(Box(maxOf(0, e.left - px), maxOf(0, e.top - py), e.right + px, e.bottom + py)) { m[it] = true }
        // A detected line mostly in that box goes whole, grown by its own thickness; one mostly elsewhere belongs to
        // other lettering
        val inside = IntArray(lines.parts.size + 1)
        for (i in 0 until size) if (m[i]) inside[lines.labels[i]]++
        for (i in 1..lines.parts.size) {
            if (inside[i] <= 0.5 * pixels(i)) continue
            val k = maxOf(5, (minOf(line(i).width, line(i).height) * 1.5).toInt())
            MaskOps.dilate(lines.maskOf(i), width, height, k).forEachIndexed { p, v ->
                if (v) m[p] = true
            }
        }
        // The original's end can run past both boxes: small marks that stand out from the art and touch the erase's
        // edge go too, judged by the part sticking out past it
        val marks = MaskOps.components(standsOut, width, height, eight = true)
        val bounds = extentOf(m)!!
        val touching = MaskOps.dilate(m, width, height, 5)
        val candidates = (0 until size).filter {
            touching[it] && standsOut[it]
        }.map { marks.labels[it] }.distinct().sorted()
        for (i in candidates) {
            if (i == 0 || marks.pixelsOf(i).any { area[it] && !m[it] }) continue
            val out = marks.pixelsOf(i).filter { !m[it] }
            if (out.isEmpty() || out.size >= 0.05 * bounds.area) continue
            val ox = out.map { it % width }
            val oy = out.map { it / width }
            if (ox.min() >= bounds.left - 40 && oy.min() >= bounds.top - 40 && ox.max() <= bounds.right + 40 &&
                oy.max() <= bounds.bottom + 40
            ) {
                MaskOps.dilate(marks.maskOf(i), width, height, 7)
                    .forEachIndexed { p, v -> if (v) m[p] = true }
            }
        }
        if (t.height > 1.5 * t.width) longColumnEnds(t, px, m)
        unlistedBubbles(m)
        for (i in 0 until size) if (innerAll[i]) m[i] = false
        // Only the outline's ink that runs on past the box: a letter's stroke lying on the outline stops inside it
        keepRunningOn(outlineInk, m)
        // A panel's border running on past the box stays too: with it gone, the fill pulls the gutter's white in
        keepRunningOn(borders, m)
        for (i in 0 until size) {
            if (m[i]) {
                erase[i] = true
                captionErased[i] = true
            }
        }
        letters += Letter(r.lettering, t, (t.left + t.right) / 2.0, (t.top + t.bottom) / 2.0, 0, 0, glyph)
    }

    // A vertical column's last character often runs past both boxes: past its ends, within its own width, what
    // stands out from the art goes, never another piece of lettering
    private fun longColumnEnds(t: Box, px: Int, m: BooleanArray) {
        val ext = BooleanArray(size)
        val xa = maxOf(0, t.left - px)
        val xb = minOf(width, t.right + px)
        val reach = Math.floorDiv(t.height, 6)
        forEachIn(Box(xa, maxOf(0, t.top - reach), xb, t.top)) { ext[it] = true }
        forEachIn(Box(xa, t.bottom, xb, minOf(height, t.bottom + reach))) { ext[it] = true }
        // An outline passing through is a long ink line across the page; a stray character is not
        val longOnes = (1..ink.parts.size).filter {
            ink.parts[it - 1].box.let { b -> hypot(b.width.toDouble(), b.height.toDouble()) } > 3 * maxOf(10, t.width)
        }.toSet()
        val nearLong = MaskOps.dilate(BooleanArray(size) { ink.labels[it] in longOnes }, width, height, 7)
        val take = BooleanArray(size) { ext[it] && standsOut[it] && !area[it] && !nearLong[it] }
        val parts = MaskOps.components(take, width, height, eight = true)
        val touching = MaskOps.dilate(m, width, height, 5)
        val hit = (0 until size).filter { touching[it] && take[it] }.map { parts.labels[it] }.filter { it > 0 }.toSet()
        MaskOps.dilate(BooleanArray(size) { parts.labels[it] in hit }, width, height, 7).forEachIndexed { p, v ->
            if (v) m[p] = true
        }
    }

    // A bubble the model listed nothing in (its English already clean) can touch this box too: its shape is cut
    // from a point on its blank paper and kept only if compact, as a bubble is and a gutter is not, so its outline is
    // kept like a listed bubble's
    private fun unlistedBubbles(m: BooleanArray) {
        val grown = MaskOps.dilate(m, width, height, 41)
        val paper = MaskOps.components(
            BooleanArray(size) {
                gray[it] > 200 && labels[it] == 0
            },
            width,
            height,
            eight = true,
        )
        val ring = (0 until size).filter { grown[it] && !m[it] && labels[it] == 0 && paper.labels[it] > 0 }
            .map { paper.labels[it] }.distinct().sorted()
        for (j in ring) {
            val part = paper.parts[j - 1]
            if (part.pixels <= 3000 || part.pixels >= QUARTER * size) continue
            val mine = paper.maskOf(j)
            val dist = ShapeOps.distance(mine, width, height, 5)
            val far = dist.indices.maxBy { dist[it] }
            val shape = sam.cut(
                Box(part.box.left, part.box.top, part.box.right, part.box.bottom),
                Point(
                    far % width,
                    far / width,
                ),
            )
            val (contours, contourParts) = Contours.outer(shape, width, height)
            val big = contours.withIndex().maxWithOrNull(compareBy({ it.value.area }, { it.index }))?.value ?: continue
            if (big.hullArea == 0.0 || big.area / big.hullArea < 0.85 || big.area > QUARTER * size) continue
            // Rounded out: on a smeared scan the shape hugs the lettering's edge, and its band would keep that ink
            val filled = ShapeOps.closeEllipse(Contours.fill(big, contourParts, width, height), width, height, 41)
            val bg = (0 until size).filter { mine[it] }.map { gray[it] }.median()!!
            outlineBand(filled, bg).forEachIndexed { p, v -> if (v) outlineInk[p] = true }
        }
    }

    /**
     * The ink of a bubble's outline: dark pixels just outside its shape, reaching as far out as the outline does where
     * no lettering is near, since a shape can sit a few pixels inside a thick outline.
     */
    private fun outlineBand(shape: BooleanArray, bg: Double): BooleanArray {
        val away = ShapeOps.distance(BooleanArray(size) { !shape[it] }, width, height, 3)
        // Near-black: a smeared scan's ghost lettering is mid-grey
        val dark = BooleanArray(size) { gray[it] < bg - 100 }
        val clear = (0 until size).filter { dark[it] && away[it] > 0 && away[it] <= 12 && !nearText15[it] }
        val reach = if (clear.size > 50) {
            minOf(8.0, ShapeOps.percentile(DoubleArray(clear.size) { away[clear[it]].toDouble() }, 90.0) + 1)
        } else {
            OUTLINE_BAND / 2.0
        }
        val limit = maxOf(OUTLINE_BAND / 2.0, reach)
        return BooleanArray(size) { away[it] > 0 && away[it] <= limit && dark[it] }
    }

    /** Takes out of [m] every part of [ink] that runs on past it. */
    private fun keepRunningOn(ink: BooleanArray, m: BooleanArray) {
        val parts = MaskOps.components(ink, width, height, eight = true)
        val past = (0 until size).filter { ink[it] && !m[it] }.map { parts.labels[it] }.filter { it > 0 }.toSet()
        for (i in 0 until size) if (parts.labels[i] in past) m[i] = false
    }

    // On a raw page every detected line near a region is its text, so one a model's short box left out goes too,
    // out to its strokes only: a frame, a border or a kept outline is never the text's
    private fun sweep(regions: List<Region>) {
        val keepOut = BooleanArray(size) { borders[it] || outlineInk[it] || keptLines[it] }
        for (r in regions) {
            if (r.lettering.isBlank() || r.lettered) continue
            val b = px(r.box)
            val near = BooleanArray(size)
            forEachIn(Box(maxOf(0, b.left - 25), maxOf(0, b.top - 25), b.right + 25, b.bottom + 25)) { near[it] = true }
            val found = (0 until size).filter { near[it] && core[it] }.map { lines.labels[it] }.distinct().sorted()
            for (i in found) {
                if (i == 0) continue
                if (lines.pixelsOf(i).count { near[it] && !erase[it] } <= 20) continue
                val k = maxOf(5, (minOf(line(i).width, line(i).height) * 0.35).toInt() or 1)
                val grown = MaskOps.dilate(lines.maskOf(i), width, height, k)
                for (p in 0 until size) {
                    if (grown[p] && near[p] && !keepOut[p] && (standsOut[p] || lines.labels[p] == i)) erase[p] = true
                }
            }
        }
    }

    // Long straight ink, a panel's border: segments of the dark ink's edges, drawn back at the ink's width
    private fun borders(): BooleanArray {
        val dark = IntArray(size) { if (gray[it] < BORDER_INK) 255 else 0 }
        val drawn = BooleanArray(size)
        Lines.segments(Lines.edges(dark, width, height), width, height, threshold = 60, minLength = 80, maxGap = 4)
            .forEach { Lines.draw(drawn, width, height, it, thickness = 5) }
        return BooleanArray(size) { drawn[it] && gray[it] < BORDER_INK }
    }

    private fun filtered(input: List<EraseRegion>): List<EraseRegion> {
        // A reader's box held to the page; one of no size in pixels, or wholly off it, has no text to erase
        val regions = input.map { it.copy(box = onPage(it.box), letterBox = it.letterBox?.let(::onPage)) }
            .filter { px(it.box).let { p -> p.right > p.left && p.bottom > p.top } }
        // No original script and only its English again: lettering already in the reader's language (a sign, a "!")
        val kept = regions.filter {
            ORIGINAL.containsMatchIn(it.original) || it.original.isBlank() || bare(it.original) != bare(it.lettering)
        }
        // A model sometimes lists one region twice: the same English over much the same spot keeps only the first
        val once = kept.filterIndexed { k, r ->
            kept.take(k).none { o -> o.lettering.trim() == r.lettering.trim() && overlap(o.box, r.box) > 0.5 }
        }
        // A model sometimes repeats a neighbouring region's line at the end of another
        val lettering = once.map { it.lettering }.toMutableList()
        for (k in once.indices) {
            for (j in once.indices) {
                val e = lettering[k].trim()
                val oe = lettering[j].trim()
                if (j != k && oe.isNotEmpty() && e.lowercase().endsWith(oe.lowercase()) && e.length > oe.length) {
                    lettering[k] = e.dropLast(oe.length).trimEnd(' ', '.')
                }
            }
        }
        return once.mapIndexed { k, r -> r.copy(lettering = lettering[k]) }
    }

    private fun onPage(b: Box) = Box(
        b.left.coerceIn(0, 1000),
        b.top.coerceIn(0, 1000),
        b.right.coerceIn(0, 1000),
        b.bottom.coerceIn(0, 1000),
    )

    private fun overlap(a: Box, b: Box): Double {
        val ix = maxOf(0, minOf(a.right, b.right) - maxOf(a.left, b.left))
        val iy = maxOf(0, minOf(a.bottom, b.bottom) - maxOf(a.top, b.top))
        return ix * iy.toDouble() / maxOf(1, minOf(a.area, b.area))
    }

    private fun bare(text: String) = text.replace(NOT_WORD, "").lowercase()

    private fun px(b: Box) = Box(
        b.left * width / 1000,
        b.top * height / 1000,
        b.right * width / 1000,
        b.bottom * height / 1000,
    )

    private fun thousandths(b: Box) = Box(
        round(b.left * 1000.0 / width).toInt(),
        round(b.top * 1000.0 / height).toInt(),
        round(b.right * 1000.0 / width).toInt(),
        round(b.bottom * 1000.0 / height).toInt(),
    )

    private fun line(label: Int) = lines.parts[label - 1].box

    private fun pixels(label: Int) = lines.parts[label - 1].pixels

    private fun linesIn(b: Box): Set<Int> {
        val found = mutableSetOf<Int>()
        forEachIn(b) { if (core[it]) found += lines.labels[it] }
        return found
    }

    private fun mainBlock(line: Int): Int {
        val counts = HashMap<Int, Int>()
        for (i in 0 until size) if (lines.labels[i] == line) counts.merge(blocks.labels[i], 1, Int::plus)
        return counts.entries.sortedBy { it.key }.maxBy { it.value }.key
    }

    private fun edgeGap(a: Box, b: Box) =
        (
            maxOf(0, maxOf(b.left, a.left) - minOf(b.right, a.right)) +
                maxOf(0, maxOf(b.top, a.top) - minOf(b.bottom, a.bottom))
            ).toDouble()

    private inline fun count(b: Box, test: (Int) -> Boolean): Int {
        var n = 0
        forEachIn(b) { if (test(it)) n++ }
        return n
    }

    /** Each pixel of [b], its rows and columns sliced as NumPy slices them (a negative index counts back). */
    private inline fun forEachIn(b: Box, action: (Int) -> Unit) {
        for (y in sliced(b.top, b.bottom, height)) for (x in sliced(b.left, b.right, width)) action(y * width + x)
    }

    /** The box around [mask]'s set pixels, right and bottom exclusive, or null for an empty mask. */
    private fun extentOf(mask: BooleanArray): Box? {
        var x0 = width
        var y0 = height
        var x1 = -1
        var y1 = -1
        for (i in 0 until size) {
            if (!mask[i]) continue
            x0 = minOf(x0, i % width)
            x1 = maxOf(x1, i % width)
            y0 = minOf(y0, i / width)
            y1 = maxOf(y1, i / width)
        }
        return if (x1 < 0) null else Box(x0, y0, x1 + 1, y1 + 1)
    }

    internal companion object {
        private const val EDGE = 4
        private const val BORDER_INK = 110
        private const val QUARTER = 0.25
        const val OUTLINE_BAND = 7
        private val ORIGINAL = Regex("[぀-ヿ㐀-鿿가-힯豈-﫿ｦ-ﾟ]")
        private val NOT_WORD = Regex("[^\\p{L}\\p{N}]+")

        /** NumPy's slice of [start] until [end] over an axis of [n]. */
        fun sliced(start: Int, end: Int, n: Int): IntRange {
            val s = if (start < 0) maxOf(0, start + n) else minOf(start, n)
            val e = if (end < 0) maxOf(0, end + n) else minOf(end, n)
            return s until e
        }

        /** NumPy's `linspace(a, b, n)` at [k], truncated to a pixel as `astype(int)` truncates. */
        fun linspace(a: Int, b: Int, n: Int, k: Int): Int = when {
            n == 1 -> a
            k == n - 1 -> b
            else -> floor(a + k * ((b - a).toDouble() / (n - 1))).toInt()
        }

        /** NumPy's median: the middle value, or the mean of the two middle ones. */
        fun List<Int>.median(): Double? {
            if (isEmpty()) return null
            val s = sorted()
            return (s[(s.size - 1) / 2] + s[s.size / 2]) / 2.0
        }

        /** The least-squares parabola through ([along], [across]): its coefficients from the square term down. */
        fun quadratic(along: List<Int>, across: List<Int>): DoubleArray {
            // Centred, so the normal equations stay well conditioned
            val mean = along.average()
            val sums = DoubleArray(5)
            val rhs = DoubleArray(3)
            for (i in along.indices) {
                val t = along[i] - mean
                var p = 1.0
                for (k in 0..4) {
                    sums[k] += p
                    if (k < 3) rhs[k] += p * across[i]
                    p *= t
                }
            }
            val m = arrayOf(
                doubleArrayOf(sums[4], sums[3], sums[2], rhs[2]),
                doubleArrayOf(sums[3], sums[2], sums[1], rhs[1]),
                doubleArrayOf(sums[2], sums[1], sums[0], rhs[0]),
            )
            for (c in 0..2) {
                val pivot = (c..2).maxBy { abs(m[it][c]) }
                m[c] = m[pivot].also { m[pivot] = m[c] }
                for (r in 0..2) {
                    if (r == c || m[c][c] == 0.0) continue
                    val f = m[r][c] / m[c][c]
                    for (k in c..3) m[r][k] -= f * m[c][k]
                }
            }
            val a = m[0][3] / m[0][0]
            val b = m[1][3] / m[1][1]
            val c0 = m[2][3] / m[2][2]
            // Back from the centred variable: a(t - mean)^2 + b(t - mean) + c
            return doubleArrayOf(a, b - 2 * a * mean, a * mean * mean - b * mean + c0)
        }
    }
}
