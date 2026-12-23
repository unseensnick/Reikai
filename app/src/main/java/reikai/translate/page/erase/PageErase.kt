package reikai.translate.page.erase

import reikai.translate.TargetScripts
import reikai.translate.page.MissedText
import reikai.translate.page.image.Box
import reikai.translate.page.image.Components
import reikai.translate.page.image.Contours
import reikai.translate.page.image.Lines
import reikai.translate.page.image.Mask
import reikai.translate.page.image.MaskOps
import reikai.translate.page.image.Point
import reikai.translate.page.image.ShapeOps
import reikai.translate.page.image.hull
import reikai.translate.page.letter.DrawnStyle
import reikai.translate.page.letter.Lettering
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.round
import kotlin.math.roundToInt

/**
 * A region of lettering the erase cleans: [box] and [letterBox] in thousandths of the page, as the readers give them;
 * [drawing] for lettering drawn into the scene, which stays as drawn; [whole] for a box read round all of its text, never shrunk to
 * the part of it the detector found; [leftOut] for a kind of text the user leaves as drawn, kept as a drawing is but
 * with no note.
 */
data class EraseRegion(
    val box: Box,
    val original: String,
    val lettering: String,
    val letterBox: Box? = null,
    val drawing: Boolean = false,
    val whole: Boolean = false,
    val leftOut: Boolean = false,
    /** Answered as a caption, which is lettered in the caption font. */
    val caption: Boolean = false,
)

/**
 * Lettering drawn into the scene, left as drawn: its English, its original's box in the page's pixels, its detected
 * lines' pixels ([ink], page indices; the box can hold only part of a column) and its colours there.
 */
class Drawn(
    val lettering: String,
    val box: Box,
    val ink: IntArray = IntArray(0),
    val style: DrawnStyle = DrawnStyle.PLAIN,
)

/** Cuts a shape out of the page: around [box], or from [point] on it when one is given (the box is then unused). */
fun interface Segmenter {
    fun cut(box: Box, point: Point?): Mask

    /** Whether a hole in a cut is a drawing left out on purpose, kept by the erase; SAM's holes were its own noise. */
    val leavesDrawings: Boolean get() = false

    /** Whether [cut] there gives a bubble the page's detector found, rather than paper a box fell back to. */
    fun found(box: Box, point: Point?): Boolean = false
}

/**
 * What the erase found: the pixels to fill, each bubble's label, the drawings kept in bubbles, the lines kept, where the
 * lettering goes, the lettering left as drawn, whose English goes in a note, and the paper's grey of each bubble
 * wiped all but edge to edge, by its label.
 */
class Erased(
    val erase: BooleanArray,
    val labels: IntArray,
    val drawings: BooleanArray,
    val keptLines: BooleanArray,
    val letters: List<Letter>,
    val drawn: List<Drawn> = emptyList(),
    val wiped: Map<Int, Int>,
)

/**
 * Erases a page's lettering and nothing else: no outline is redrawn and no art repainted. The spike's rules, ported
 * whole. Inside a bubble's shape ([Segmenter]), everything that is not paper goes, kept inside the
 * outline, while ink joined to the outline that is not text (a joined bubble's dividing line) stays. A caption on art
 * loses its box and the detected lines mostly inside it, never a panel border or a kept outline. On a raw page every
 * detected line near a region goes too. Each rule works on the box round the shapes it reads, never the whole page.
 * The rules and their reasons: `docs/dev/subsystems/manga-page-translation.md`.
 */
class PageErase(
    private val gray: IntArray,
    /** The text detector's mask at the page's size, before it is grown to the strokes. */
    private val core: BooleanArray,
    private val width: Int,
    private val height: Int,
    private val raw: Boolean,
    /** The page's colours, 0xAARRGGBB, which drawn lettering's English is set in; none sets it plain. */
    private val colours: IntArray? = null,
    /**
     * How far the erase grows past a caption's box and lines, against how it always has. Not a bubble's lines: their
     * growth also sizes the ring that decides whether a line is the bubble's own, so scaling it moved that test.
     */
    private val grow: Double = 1.0,
    private val shapes: Segmenter,
) {
    private val size = width * height
    private val page = Box(0, 0, width, height)

    // The spike clips a region's box a pixel short of the page's right and bottom edges
    private val clip = Box(0, 0, width - 1, height - 1)
    private val coreMask = Mask.page(width, height, core)
    private val lines = MaskOps.components(coreMask, eight = true)
    private val pageGlyph = lines.parts.map { minOf(it.box.width, it.box.height) }.median()?.toInt() ?: 15

    // Lines under two glyphs apart: a bubble's columns, a caption's lines (as the spike grouped them, which parity holds)
    private val blocks = MaskOps.components(MaskOps.dilate(coreMask, 2 * pageGlyph), eight = true)

    // The map marks line cores; grown to the strokes
    private val area = MaskOps.dilate(coreMask, 15).toPage()
    private val standsOut by lazy {
        val median = ShapeOps.median(gray, width, height, 31)
        BooleanArray(size) { abs(gray[it] - median[it]) > 25 }
    }
    private val marks by lazy { MaskOps.components(Mask.page(width, height, standsOut), eight = true) }

    // Read only by a caption and a raw page's sweep
    private val borders by lazy { Lines.panelBorders(gray, width, height) }
    private val borderParts by lazy { MaskOps.components(Mask.page(width, height, borders), eight = true) }
    private val nearText5 by lazy { MaskOps.dilate(Mask.page(width, height, area), 5).toPage() }
    private val nearText7 by lazy { MaskOps.dilate(coreMask, 7).toPage() }
    private val nearText15 by lazy { MaskOps.dilate(Mask.page(width, height, area), 15).toPage() }

    // Each piece of ink, by its label, whether most of it lies within 15 px of detected text
    private val letteringInk by lazy { lettering() }
    private val ink by lazy {
        MaskOps.components(Mask.page(width, height, BooleanArray(size) { gray[it] < 110 }), eight = true)
    }

    private val keptLines = BooleanArray(size)

    // Of the kept lines, the dividing line followed on behind lettering, which lies near text by design
    private val followedLines = BooleanArray(size)
    private val bubbleWiped = BooleanArray(size)
    private val captionErased = BooleanArray(size)
    private val erase = BooleanArray(size)
    private val outlineInk = BooleanArray(size)

    // Both label the whole page and every caption reads them, so each is kept until a bubble changes what it is of
    private var outlineParts: Components? = null
    private var blankPaper: Components? = null
    private val innerAll = BooleanArray(size)
    private val labels = IntArray(size)
    private val drawings = BooleanArray(size)

    // Each bubble's box, so a bubble is read back without a pass over the page
    private val bubbles = HashMap<Int, Box>()
    private val wipedPaper = HashMap<Int, Int>()
    private var lastBubble = 0
    private val letters = mutableListOf<Letter>()

    /** A region as the erase works on it: its boxes change as its text is found. */
    private class Region(source: EraseRegion, val at: Int) {
        var box = source.box
        var letterBox = source.letterBox
        val original = source.original
        val lettering = source.lettering
        val drawing = source.drawing
        val whole = source.whole
        val leftOut = source.leftOut
        val caption = source.caption

        /** Lines the box held that the main block rule left out: another block's text, or the next column. */
        var dropped: Set<Int> = emptySet()

        /** The box as the model gave it, held to the page, before the erase shrank or grew it. */
        var model: Box? = null
    }

    fun run(input: List<EraseRegion>): Erased {
        val all = filtered(input).map { (at, r) -> Region(r, at) }
        // Lettering drawn into the scene, or of a kind left as drawn, stays. Drawn lettering takes any region mostly
        // inside it with it, the same text read again; a kind left out does not, since a sound effect's box may hold a
        // bubble that is translated
        val kept = all.filter { it.drawing || it.leftOut }
        val drawn = all.filter { it.drawing }
        // A region whose text the erase finds on a drawn column, the reader's box round all of it or its top alone, is the
        // same text too
        val others = all.filter { !it.drawing }.map { px(it.box) }
        // Each column on its own, as a box round all of a wide sign's would take in a bubble's text between them
        val drawnColumns = drawn.flatMap { columnLines(px(it.box), others) }.map { reached(listOf(it)) }
        // Drawn lettering is still a neighbour no other region's box may grow onto
        val regions = all.filter { r -> !r.leftOut && drawn.none { r.box.shareIn(it.box) > 0.5 } }
            .filter { r -> r.lettering.isBlank() || cleaned(r, all, drawnColumns) }
        if (raw) sweep(regions)
        // Lettering left as drawn stays whole, whatever box round it another region's erase took
        // As far as a left-out region's own restore reaches, so a translated neighbour's strokes past its shrunk box stay
        // erased
        val cleanedBoxes = regions.map { drawnArea(px(it.box)) }
        for (d in kept) {
            forEachIn(drawnArea(px(d.box), if (d.drawing) others else null)) { i ->
                // A kind left out keeps only its own pixels: a translated neighbour's text is not brought back under its
                // English
                if (d.drawing || cleanedBoxes.none { it.holdsIndex(i, width) }) erase[i] = false
            }
        }
        // A line one bubble kept stays even where a neighbour bubble's wipe covers it; a caption keeps its own rules. Not
        // where its ink lies mostly within 15 px of detected text, unless followed on behind lettering as a dividing
        // line: that is a glyph whose foot runs past the detector's line, which a bubble below took for the line it
        // shares with the one above
        for (i in 0 until size) {
            if (keptLines[i] && bubbleWiped[i] && !captionErased[i] &&
                (followedLines[i] || !letteringInk[ink.label(i)])
            ) {
                erase[i] = false
            }
        }
        // LaMa darkens the page edge it is given
        for (i in 0 until size) {
            val x = i % width
            val y = i / width
            if (x < EDGE || y < EDGE || x >= width - EDGE || y >= height - EDGE) erase[i] = false
        }
        return Erased(
            erase,
            labels,
            drawings,
            keptLines,
            Letters.arranged(letters, lines),
            kept.filter { !it.leftOut }.map {
                val ink = drawnLines(px(it.box), others).flatMap { line -> lines.pixelsOf(line).asList() }.toIntArray()
                Drawn(
                    it.lettering,
                    px(it.box),
                    ink,
                    colours?.let { c -> DrawnStyle.of(c, width, height, ink) } ?: DrawnStyle.PLAIN,
                )
            },
            wipedPaper,
        )
    }

    // Each piece of ink, by its label, whether most of it lies within 15 px of detected text
    private fun lettering(): BooleanArray {
        val inText = IntArray(ink.parts.size + 1)
        for (i in 0 until size) if (nearText15[i]) inText[ink.label(i)]++
        return BooleanArray(ink.parts.size + 1) { it > 0 && inText[it] > 0.5 * ink.parts[it - 1].pixels }
    }

    /** Cleans [r] and answers true, or answers false where the text found for it is drawn lettering's, read again. */
    private fun cleaned(r: Region, regions: List<Region>, drawnColumns: List<Box>): Boolean {
        var t = px(r.box).heldTo(clip)
        r.model = t
        // A model's box can run far past its text: when the lines in it fill under half of it, it shrinks to them
        val held = IntArray(lines.parts.size + 1)
        forEachIn(t) { held[lines.label(it)]++ }
        var inBox = (1..lines.parts.size).filter { held[it] > 0.5 * pixels(it) }
        if (inBox.size > 1 && raw) {
            // On a raw page only the main block counts: a sign under a bubble the box takes in is other text
            val block = inBox.map(::mainBlock)
            val main = block.distinct().sorted().maxBy { m ->
                inBox.zip(block).filter { it.second == m }.sumOf { pixels(it.first) }
            }
            val all = inBox
            inBox = inBox.zip(block).filter { it.second == main }.map { it.first }
            r.dropped = all.toSet() - inBox.toSet()
            // A dropped line that carries the main block's column on (across it by half, within a line and a half
            // down it, no outline between) is the same text: a column whose glyphs the core marks apart
            var grew = true
            while (grew) {
                grew = false
                for (i in r.dropped.toList()) {
                    if (inBox.any { carries(i, it) }) {
                        inBox = inBox + i
                        r.dropped = r.dropped - i
                        grew = true
                    }
                }
            }
        }
        // The original's glyph size (the detector marks about three quarters of a glyph), the lettering's guide
        val glyph = inBox.map { minOf(line(it).width, line(it).height) }.median()?.let { 1.3 * it } ?: 0.0
        var s = t
        val modelArea = t.area
        if (inBox.isNotEmpty()) {
            val text = Box.around(inBox.map(::line))
            // A box read round all of its text is not shrunk to the part of it the detector found
            if (text.area < 0.5 * t.area && !r.whole) {
                t = text.grown(12, within = t)
                // Blank paper is still looked for a little around the text, within the model's box
                s = t.grown(40, within = s)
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
            if (moved) s = s union t
        }
        // A close-up's lettering box that barely meets its region boxed something else (a sign beside a bubble)
        r.letterBox?.let { lb ->
            val l = px(lb)
            val inter = l.intersectionArea(t)
            if (inter < 0.3 * maxOf(1, l.area)) r.letterBox = null
        }
        if (drawnColumns.any { t.shareIn(it) > 0.5 }) return false
        shapeOf(r, t, s, glyph)
        return true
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
        val others = regions.filter { it !== r && it.lettering.isNotBlank() }.map { inPage(px(it.box)) }
        val ownBox = Box.around(own.map(::line))
        val extent = Mask.of(width, height, ownBox) { p -> lines.label(p) in own && others.none { has(it, p) } }
            .extent() ?: Mask.of(width, height, ownBox) { lines.label(it) in own }.extent()!!
        var t = box
        // The box was beside its text: the text's own extent replaces it
        val text = Box(extent.left - 6, extent.top - 6, extent.right - 1 + 7, extent.bottom - 1 + 7)
        if (seeded) t = text
        val union = t union text
        val onto = others.any { o -> union.intersectionArea(o) > 0.3 * maxOf(1, o.area) }
        // The lines the box already holds part of are its own text, so reaching the rest of them is never too far: a
        // box over only a column's foot, kept short of it, has its bubble judged without its text, as art
        val held = Box.around(listOf(t) + start.map(::line))
        if (onto || union.area > 2 * maxOf(modelArea, held.area)) return t to false
        t = union.heldTo(clip)
        r.box = thousandths(t)
        return t to true
    }

    private fun joins(i: Int, j: Int, reach: Int, nearText: BooleanArray): Boolean {
        val a = line(i)
        val b = line(j)
        val dx = maxOf(0, a.gapX(b))
        val dy = maxOf(0, a.gapY(b))
        return dx <= reach && dy <= reach && !crosses(a, b, nearText)
    }

    private fun carries(i: Int, j: Int): Boolean {
        val a = line(i)
        val b = line(j)
        val across = -a.gapX(b)
        val down = a.gapY(b)
        val thick = maxOf(minOf(a.width, a.height), minOf(b.width, b.height))
        return across >= 0.5 * minOf(a.width, b.width) && down <= 1.5 * thick && !crosses(a, b, nearText7)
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

    // The shape is asked for with the box and a point on its blank paper, so it is the bubble rather than the text block
    private fun shapeOf(r: Region, t: Box, s: Box, glyph: Double) {
        val grown = t.grown(Math.floorDiv(t.width, 6), Math.floorDiv(t.height, 6), within = clip)
        val searched = inPage(s)
        // A bubble's paper is the bright part of its own box, grey or white
        val paperLevel = ShapeOps.percentile(
            IntArray(maxOf(0, searched.width) * maxOf(0, searched.height)).also { v ->
                var n = 0
                forEachIn(s) { v[n++] = gray[it] }
            },
            90.0,
        ) - 25
        // A thin grey frame is a wall too
        var blank = Mask.of(width, height, searched) {
            gray[it] > paperLevel && !nearText5[it] && gray[it] >= paperLevel - 40
        }
        // Only the paper walled in with the text: past a caption box's frame lies the panel's open white
        val parts = MaskOps.components(blank, eight = false)
        if (parts.parts.size > 1) {
            val inner = IntArray(parts.parts.size + 1)
            forEachIn(t) { inner[parts.label(it)]++ }
            inner[0] = 0
            if (inner.max() > 0) {
                val best = inner.indices.first { inner[it] == inner.max() }
                blank = parts.maskOf(best)
            }
        }
        val dist = ShapeOps.distance(blank, 5)
        val far = dist.argmax()?.takeIf { dist[it] > 2 }
        val point = far?.let { Point(it % width, it / width) }
        val ownText = Mask.of(width, height, inPage(t)) { area[it] }
        val known = labels[(t.top + t.bottom) / 2 * width + (t.left + t.right) / 2]
        var given = when {
            known != 0 -> Mask.of(width, height, bubbles.getValue(known)) { labels[it] == known }
            point != null -> shapes.cut(grown, point).tight()
            else -> Mask.empty(width, height)
        }
        // Ink lines and text are walls: a caption across the outline closes the gap it made
        var mask = if (known == 0 &&
            point != null
        ) {
            piece(given, point, minOf(110.0, paperLevel - 60), ownText)
        } else {
            given
        }
        // The point gave nothing bubble-sized: fall back to the box, unless the paper spans the box (a box drawn round
        // a caption's frame holds a little more than the paper, and a shape from the box can spill past the frame)
        val extent = mask.extent() ?: Box(0, 0, 1, 1)
        val span = (extent.width - 1) * (extent.height - 1)
        val count = mask.count()
        val spans = span >= 0.85 * t.area && count >= 0.7 * span
        var cutAt = point
        if (known == 0 && count < t.area && !spans) {
            given = shapes.cut(grown, null).tight()
            mask = given
            cutAt = null
        }
        val (contours, contourParts) = Contours.outer(mask)
        // OpenCV lists contours last found first, so of two the same size the later one wins, as there
        val largest = contours.withIndex().maxWithOrNull(compareBy({ it.value.area }, { it.index }))?.value
        var solid = largest?.let { Contours.fill(it, contourParts) } ?: Mask.empty(width, height)
        // A drawing in the bubble stays out of it, so it is kept and lettered round rather than wiped. A known bubble's
        // label holes another bubble's label too, so there only the drawings found when it was cut count
        if (shapes.leavesDrawings) {
            val filled = ShapeOps.fillHoles(given)
            val drawn = Mask.of(width, height, filled.win) {
                filled[it] && !given[it] && solid[it] && (known == 0 || drawings[it])
            }
            if (!drawn.isEmpty()) {
                drawn.into(drawings)
                solid = Mask.of(width, height, solid.win) { solid[it] && !drawn[it] }
            }
        }
        val bg = ShapeOps.erode(solid, 7).let { cut ->
            buildList { cut.forEachSet { if (!area[it]) add(gray[it]) } }.median()
        } ?: 255.0
        val rim = largest?.points.orEmpty()
        val outlined = if (rim.isEmpty()) {
            0.0
        } else {
            // The dark ink a few pixels round the rim, all a rim point can reach
            val near = solid.extent()!!.grown(4, within = page)
            val darkOut = MaskOps.dilate(Mask.of(width, height, near) { gray[it] < 110 && !solid[it] }, 7)
            rim.count { darkOut[it.x, it.y] } / rim.size.toDouble()
        }
        // A shape an outline mostly closes takes its own lines before it is judged, or a notch under them would fail
        // it as a bubble; open paper takes them only once it is one, or a word on the bare page would make it one
        val early = if (outlined > 0.5) ownLines(t, solid, bg).also { solid = it.second }.first else null
        val inner = ShapeOps.erode(solid, 7)
        val paper = buildList { inner.forEachSet { if (!area[it]) add(gray[it]) } }
        val ownCount = ownText.count()
        var ownInside = 0
        ownText.forEachSet { if (solid[it]) ownInside++ }
        val inside = ownInside / maxOf(1, ownCount).toDouble()
        val innerCount = inner.count()
        val paperFrac = if (paper.isEmpty()) 0.0 else paper.count { abs(it - bg) < 30 } / paper.size.toDouble()
        var isBubble = inside > 0.6 && innerCount > t.area * 0.8 && innerCount < QUARTER * size &&
            paper.isNotEmpty() && paperFrac > 0.85
        // Or a shape mostly paper and closed by a dark outline: a box can run past a narrow bubble, and a bubble's
        // paper can shade, but an outline all round is a bubble's
        if (!isBubble && inside > 0.6 && innerCount > 0 && innerCount < QUARTER * size && paper.isNotEmpty() &&
            paperFrac > 0.9
        ) {
            // A shape mostly text is the text block itself (SAM's answer to a box over dense lettering, the white edge of
            // lettering outlined on the art), unless the detector found a bubble there: a balloon lettered edge to edge
            isBubble = outlined > 0.8 &&
                (innerCount > 1.5 * maxOf(1, ownCount) || shapes.found(grown, cutAt))
        }
        if (isBubble) {
            val strokes = early ?: ownLines(t, solid, bg).also { solid = it.second }.first
            strokes.into(erase)
            wiped(r, t, solid, if (early != null) inner else ShapeOps.erode(solid, 7), bg, glyph, outlined > 0.8)
        } else {
            captioned(r, t, glyph)
        }
    }

    // A line of the region's own text on the shape's paper joins the shape, with the paper around it, even where the
    // shape left a notch under it; the strokes returned are erased, if the shape is a bubble, whichever part of a joined
    // bubble they lie nearest, or their edges go to LaMa as art and come back as a ghost. Answers the strokes and the
    // shape with its lines
    private fun ownLines(t: Box, shape: Mask, bg: Double): Pair<Mask, Mask> {
        var solid = shape
        var strokes = Mask.empty(width, height)
        val found = sortedSetOf<Int>()
        forEachIn(t) { if (core[it]) found += lines.label(it) }
        for (i in found) {
            if (i == 0) continue
            val pixels = lines.pixelsOf(i)
            var inBox = 0
            forEachIn(t) { if (lines.label(it) == i) inBox++ }
            if (inBox < 0.8 * pixels.size) continue
            // In the shape already: only its strokes, which can run past the shape
            val held = pixels.count { solid[it] } > 0.95 * pixels.size
            val line = lines.maskOf(i)
            val k = maxOf(5, (minOf(line(i).width, line(i).height) * 0.35).toInt() or 1)
            val grown = MaskOps.dilate(line, k)
            val around = MaskOps.dilate(line, k + 12)
            val ring = Mask.of(width, height, around.win) { around[it] && !grown[it] && !area[it] }
            var even = 0
            ring.forEachSet { if (abs(gray[it] - bg) < 30) even++ }
            val ringCount = ring.count()
            if (ringCount == 0 || even <= 0.85 * ringCount) continue
            val near = MaskOps.dilate(line, k + 6)
            if (held) {
                // The strokes past the shape too, but no dark ink that runs on past the line's surroundings: an outline
                val reach = around.extent()!!
                strokes += Mask.of(width, height, around.win) {
                    grown[it] || (
                        near[it] && abs(gray[it] - bg) > 12 &&
                            ink.label(it).let { l -> l == 0 || ink.parts[l - 1].box.let { b -> b.heldTo(reach) == b } }
                        )
                }
                continue
            }
            solid += Mask.of(width, height, around.win) { grown[it] || ring[it] }
            strokes += Mask.of(width, height, around.win) { grown[it] || (near[it] && abs(gray[it] - bg) > 12) }
        }
        return strokes to solid
    }

    // The paper inside the shape that the point reaches without crossing a wall (darker than [wallBelow], or text),
    // holes filled
    private fun piece(m: Mask, point: Point, wallBelow: Double, ownText: Mask): Mask {
        if (m.isEmpty()) return m
        val reach = MaskOps.components(
            Mask.of(width, height, m.win) { m[it] && !(gray[it] < wallBelow || area[it]) },
            eight = false,
        )
        val k = reach.label(point.y * width + point.x)
        if (k == 0) return m.none()
        var part = reach.maskOf(k)
        // A gap where an outline meets a panel border lets the paper run out into the panel: a path a few pixels wide
        // is a leak, cut when that drops a large share and the cut shape still holds the region's own text
        val body = Mask.of(width, height, m.win) { part[it] || (area[it] && m[it]) }
        val eroded = MaskOps.components(ShapeOps.erode(body, 7), eight = false)
        val at = eroded.label(point.y * width + point.x)
        if (eroded.parts.size > 1 && at != 0) {
            val core = MaskOps.dilate(eroded.maskOf(at), 7)
            val cut = Mask.of(width, height, core.win) { core[it] && part[it] }
            val filled = filledWithin(cut, m)
            val ownCount = ownText.count()
            var heldCount = 0
            ownText.forEachSet { if (filled[it]) heldCount++ }
            val held = if (ownCount == 0) 0.0 else heldCount / ownCount.toDouble()
            if (cut.count() < 0.7 * part.count() && held > 0.6) part = cut
        }
        // Text pressed against the outline leaves a notch wider than the closing reaches (a column of text running to
        // the bubble's top): the text joined to the paper is part of the bubble. Only a bubble detector's shape, which
        // already stops at the outline; SAM's runs past it, and the paper a wall of text cuts off is how it is trimmed
        if (!shapes.leavesDrawings) return filledWithin(part, m)
        val joined = MaskOps.components(
            Mask.of(width, height, m.win) { part[it] || (area[it] && m[it]) },
            eight = false,
        )
        val own = joined.label(point.y * width + point.x)
        return filledWithin(if (own == 0) part else joined.maskOf(own), m)
    }

    // Text pressed against the outline leaves a notch, not a hole: closed, but only within the shape itself
    private fun filledWithin(part: Mask, m: Mask): Mask {
        val closed = ShapeOps.closeEllipse(part, 41)
        return ShapeOps.fillHoles(Mask.of(width, height, closed.win) { closed[it] && m[it] })
    }

    // Everything that is not paper inside the bubble is lettering
    private fun wiped(r: Region, t: Box, solid: Mask, inner: Mask, bg: Double, glyph: Double, closed: Boolean) {
        val shrunk = ShapeOps.erode(solid, 3)
        val mark = Mask.of(width, height, shrunk.win) { shrunk[it] && (abs(gray[it] - bg) > 12 || area[it]) }
        // The artist's lines inside the shape (a joined bubble's dividing line) join its outline outside the shape;
        // lettering does not, and where it touches the outline the text detector has it. Such a line is kept whole,
        // however far it runs
        val around = MaskOps.dilate(solid, 9)
        val touching = BooleanArray(ink.parts.size + 1)
        var reached: Box? = null
        around.forEachSet {
            val label = ink.label(it)
            if (label > 0 && !touching[label] && !solid[it]) {
                touching[label] = true
                val box = ink.parts[label - 1].box
                reached = reached?.union(box) ?: box
            }
        }
        val joined = reached?.let { box ->
            Mask.of(width, height, box) {
                ink.label(it).let { label -> label > 0 && touching[label] } && !nearText5[it]
            }
        } ?: Mask.empty(width, height)
        // Of that ink only what runs along the bubble's edge is outline, plus long pieces inside (a dividing line);
        // a short squiggle joined to the outline is lettering that touched it
        val edgeBand = MaskOps.dilate(solid, 13)
        val pieces = MaskOps.components(
            Mask.of(width, height, joined.win) { joined[it] && !(edgeBand[it] && !shrunk[it]) },
            eight = true,
        )
        val diagonal = solid.extent()?.let { hypot(it.width.toDouble(), it.height.toDouble()) } ?: 0.0
        val long = (1..pieces.parts.size).filter {
            pieces.parts[it - 1].box.let { b -> hypot(b.width.toDouble(), b.height.toDouble()) } > 0.15 * diagonal
        }.toSet()
        val keptBox = if (joined.isEmpty()) solid.win else joined.win union solid.win
        val kept = Mask.of(width, height, keptBox) {
            (joined[it] && edgeBand[it] && !shrunk[it]) || pieces.label(it) in long
        }
        val lobes = lobes(solid, t)
        if (lobes != null) {
            // A joined bubble's dividing line runs on behind lettering, where the detector's area hid it: each long
            // piece is followed past its ends along its own curve, and the dark ink on that path is kept
            for (i in long.sorted()) followed(pieces, i, solid, lobes.seam, kept)
        }
        val wipe = Mask.of(width, height, mark.win) { mark[it] && !kept[it] }
        if (lobes != null) {
            // A joined bubble can hold lettering the model never listed: only the lobes this region's boxes fall in
            // are wiped, so another lobe keeps what it says
            var o = t
            r.letterBox?.let { o = o union px(it) }
            val got = IntArray(lobes.count + 1)
            forEachIn(o) { if (solid[it]) got[lobes.nearest(it)]++ }
            val total = got.sum()
            val parts = (1..lobes.count).filter { got[it] > 0.2 * total }.toSet()
            wipe.forEachSet { if (lobes.nearest(it) !in parts) wipe[it] = false }
        }
        kept.into(keptLines)
        // A piece of lettering lying mostly well inside the shape goes whole once the wipe reaches it, its strokes past
        // the shape too, within a glyph of its text: the shape's edge can run through it (a brush title on open paper,
        // its first stroke the paper's wall). A frame close round its text hugs the edge instead
        val inShape = IntArray(ink.parts.size + 1)
        ShapeOps.erode(solid, DEEP).forEachSet { inShape[ink.label(it)]++ }
        fun ownInk(label: Int) = label > 0 && letteringInk[label] && inShape[label] > 0.5 * ink.parts[label - 1].pixels
        val reach = t.grown(glyph.toInt(), within = page)
        val wipes = BooleanArray(ink.parts.size + 1)
        wipe.forEachSet { wipes[ink.label(it)] = true }
        for (label in 1..ink.parts.size) {
            val b = ink.parts[label - 1].box
            if (!wipes[label] || !ownInk(label) || b.left < reach.left || b.top < reach.top || b.right > reach.right ||
                b.bottom > reach.bottom
            ) {
                continue
            }
            MaskOps.dilate(ink.maskOf(label), 3).forEachSet {
                erase[it] = true
                bubbleWiped[it] = true
            }
        }
        // The outline is protected above, so the wipe may reach it
        MaskOps.dilate(wipe, 3).forEachSet {
            if (shrunk[it] && !kept[it]) {
                erase[it] = true
                bubbleWiped[it] = true
            }
        }
        val shared = buildList { inner.forEachSet { add(labels[it]) } }
        val previous = shared.groupingBy { it }.eachCount().let { counts ->
            if (shared.none { it != 0 }) 0 else counts.entries.sortedBy { it.key }.maxBy { it.value }.key
        }
        val bubble = if (previous != 0 && shared.count { it == previous } > 0.5 * shared.size) {
            previous
        } else {
            lastBubble + 1
        }
        var labelled = false
        solid.forEachSet {
            if (labels[it] == 0) {
                labels[it] = bubble
                labelled = true
            }
        }
        if (labelled) {
            blankPaper = null
            lastBubble = maxOf(lastBubble, bubble)
            bubbles[bubble] = bubbles[bubble]?.union(solid.win) ?: solid.win
        }
        // Lettered edge to edge, a bubble keeps no untouched paper for the fill to blend from; closed by its outline, its
        // paper's grey is the fill's to use. A shape leaked onto the art is left to LaMa, which draws the art back
        // Its paper clear of the text even, too: a shaded or toned bubble is LaMa's
        var clear = 0
        var even = 0
        shrunk.forEachSet {
            if (!area[it]) {
                clear++
                if (abs(gray[it] - bg) <= EVEN) even++
            }
        }
        if (closed && wipe.count() > WIPED_WHOLE * shrunk.count() && even >= EVEN_SHARE * clear) {
            wipedPaper[bubble] = bg.roundToInt()
        }
        inner.into(innerAll)
        // The outline's ink in a thin band just outside the shape: a caption lettered across the outline erases its
        // box, and would take that stretch of outline with it
        ShapeOps.dilateEllipse(solid, OUTLINE_BAND).forEachSet {
            if (!solid[it] && gray[it] < bg - 60) outlineInk[it] = true
        }
        outlineParts = null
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
        val lobe = lobes?.nearest(minOf(height - 1, cy.toInt()) * width + minOf(width - 1, cx.toInt())) ?: 0
        letters += Letter(r.lettering, t, cx, cy, bubble, lobe, glyph, from = listOf(r.at), caption = r.caption)
    }

    /** A joined bubble's round parts over [win]: each pixel's nearest core, and the seam where two parts meet. */
    private class Lobes(val count: Int, val win: Box, private val near: IntArray, val seam: Mask, val width: Int) {
        fun nearest(p: Int): Int {
            val y = p / width
            val x = p - y * width
            require(win.holds(x, y)) { "($x, $y) outside $win" }
            return near[win.localIndex(x, y)]
        }
    }

    // A wide neck joins the parts' cores at half depth, so the depth rises until the shape splits into parts of a
    // real size, or stays one part. The map covers the shape and [t]'s middle, where its lettering may centre
    private fun lobes(solid: Mask, t: Box): Lobes? {
        val depth = ShapeOps.distance(solid, 5)
        val deepest = depth.max()
        for (share in floatArrayOf(0.5f, 0.6f, 0.7f)) {
            val cores = MaskOps.components(
                Mask.of(width, height, depth.win) {
                    depth[it] > share * deepest
                },
                eight = true,
            )
            val sizes = cores.parts.map { it.pixels }
            if (cores.parts.size < 2 || sizes.min() <= 0.1 * sizes.max()) continue
            val middle = minOf(height - 1, ((t.top + t.bottom) / 2.0).toInt()) * width +
                minOf(width - 1, ((t.left + t.right) / 2.0).toInt())
            val mx = middle % width
            val my = middle / width
            // Past the seam's own reach round the shape, so the seam inside it is the whole page's
            val win = (solid.extent()!! union Box(mx, my, mx + 1, my + 1)).grown(LOBE_REACH, within = page)
            val maps = (1..cores.parts.size).map { k -> ShapeOps.distanceTo(cores.maskOf(k), win, 5) }
            val nearest = IntArray(win.area) { i -> maps.indices.minBy { maps[it].values[i] } + 1 }
            val boundary = BooleanArray(win.area) { i ->
                val x = i % win.width
                val y = i / win.width
                var differs = false
                for (dy in -1..1) {
                    for (dx in -1..1) {
                        val nx = x + dx
                        val ny = y + dy
                        if (nx in 0 until win.width && ny in 0 until win.height &&
                            nearest[ny * win.width + nx] != nearest[i]
                        ) {
                            differs = true
                        }
                    }
                }
                differs
            }
            return Lobes(cores.parts.size, win, nearest, MaskOps.dilate(Mask(width, height, win, boundary), 9), width)
        }
        return null
    }

    private fun followed(pieces: Components, i: Int, solid: Mask, seam: Mask, kept: Mask) {
        val xs = mutableListOf<Int>()
        val ys = mutableListOf<Int>()
        for (p in pieces.pixelsOf(i)) {
            xs += p % width
            ys += p / width
        }
        val tall = ys.max() - ys.min() >= xs.max() - xs.min()
        val along = if (tall) ys else xs
        val across = if (tall) xs else ys
        val run = along.max() - along.min()
        if (run < 20) return
        val fit = quadratic(along, across)
        val reach = (0.5 * run).toInt()
        // Drawn on the whole page, as the spike clips its lines to the page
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
        solid.forEachSet {
            if (path[it] && gray[it] < 110 && seam[it]) {
                kept[it] = true
                followedLines[it] = true
            }
        }
    }

    // The original's box, grown a little for the lettering's outline, all of it goes, with the box around all the
    // lettering the close-up read gave, since a scanlator's English often runs well past the original column
    private fun captioned(r: Region, t: Box, glyph: Double) {
        var e = t
        r.letterBox?.let { e = e union px(it) }
        val px = grown(maxOf(6, Math.floorDiv(e.width, 12)))
        val py = grown(maxOf(6, Math.floorDiv(e.height, 12)))
        var m = Mask.of(width, height, e.grown(px, py, within = page)) { true }
        // A detected line mostly in that box goes whole, grown by its own thickness; one mostly elsewhere belongs to
        // other lettering. A slanted line's box is far thicker than its strokes, so its thickness is its band's
        val inside = IntArray(lines.parts.size + 1)
        m.forEachSet { inside[lines.label(it)]++ }
        // A caption whose every line is slanted erases its lines' convex hull grown by their deepest band, not the
        // upright box, which takes a wedge of art each side of the slant
        val held = (1..lines.parts.size).filter { inside[it] > 0.5 * pixels(it) }
        val slanted = held.isNotEmpty() && r.letterBox == null && held.all { band(it) < SLANTED * side(it) }
        if (slanted) {
            val filled = BooleanArray(width * height)
            val points = held.flatMap { i -> lines.pixelsOf(i).map { Point(it % width, it / width) } }
            Lines.fillConvexPoly(filled, width, height, hull(points))
            m = MaskOps.dilate(Mask.page(width, height, filled), maxOf(1, held.maxOf { band(it) }.toInt()))
        }
        for (i in 1..lines.parts.size) {
            if (inside[i] <= 0.5 * pixels(i)) continue
            val k = grown(maxOf(5, grownBy(i)))
            m += MaskOps.dilate(lines.maskOf(i), k)
        }
        // Lettered in light fill and dark outline, as a slanted sound effect over art is (0.43 of 分秒必爭's core),
        // only its strokes go, grown a pixel for their anti-aliased edge: the art between and under the glyphs stays
        // for the fill to meet. Coloured lettering, its outline alone dark, keeps the hull; on white or black ground
        // the ground reads as strokes and the hull goes whole, its lettering's fill inside the detected lines anyway
        if (slanted) {
            fun ink(p: Int) = gray[p] > STROKE_LIGHT || gray[p] < STROKE_DARK
            val core = held.flatMap { lines.pixelsOf(it).asList() }
            if (core.count(::ink) >= STROKE_SHARE * core.size) {
                val whole = m
                val strokes = MaskOps.dilate(Mask.of(width, height, whole.win) { whole[it] && ink(it) }, STROKE_GROW)
                m = Mask.of(width, height, strokes.win) { strokes[it] && whole[it] }
            }
        }
        // The original's end can run past both boxes: small marks that stand out from the art and touch the erase's
        // edge go too, judged by the part sticking out past it
        val bounds = m.extent()!!
        val candidates = sortedSetOf<Int>()
        MaskOps.dilate(m, 5).forEachSet { if (standsOut[it]) candidates += marks.label(it) }
        for (i in candidates) {
            if (i == 0 || marks.pixelsOf(i).any { area[it] && !m[it] }) continue
            val out = marks.pixelsOf(i).filter { !m[it] }
            if (out.isEmpty() || out.size >= 0.05 * bounds.area) continue
            val ox = out.map { it % width }
            val oy = out.map { it / width }
            if (ox.min() >= bounds.left - 40 && oy.min() >= bounds.top - 40 && ox.max() <= bounds.right + 40 &&
                oy.max() <= bounds.bottom + 40
            ) {
                m += MaskOps.dilate(marks.maskOf(i), 7)
            }
        }
        if (t.isUpright) m = longColumnEnds(t, px, m)
        unlistedBubbles(m)
        m = Mask.of(width, height, m.win) { m[it] && !innerAll[it] }
        // Only the outline's ink that runs on past the box: a letter's stroke lying on the outline stops inside it
        val outlines = outlineParts
            ?: MaskOps.components(Mask.page(width, height, outlineInk), eight = true).also { outlineParts = it }
        m = keepRunningOn(outlines, m)
        // A panel's border running on past the box stays too: with it gone, the fill pulls the gutter's white in
        m = keepRunningOn(borderParts, m)
        m.forEachSet {
            erase[it] = true
            captionErased[it] = true
        }
        // A slanted line's box is as tall as its slant, so its short side sizes the English to the slant: with one held,
        // the glyph is at most the characters' pitch along the lines, their length over the original's characters. Not
        // a box read round all of its text: there the detector found only part of it, so the lines carry fewer
        val chars = MissedText.glyphsOf(r.original)
        val size = if (chars > 0 && !r.whole && held.any { band(it) < SLANTED * side(it) }) {
            minOf(glyph, held.sumOf { hypot(line(it).width.toDouble(), line(it).height.toDouble()) } / chars)
        } else {
            glyph
        }
        val middle = (t.left + t.right) / 2.0
        letters += Letter(
            r.lettering,
            t,
            middle,
            (t.top + t.bottom) / 2.0,
            0,
            0,
            size,
            from = listOf(r.at),
            caption = r.caption,
        )
    }

    // A vertical column's last character often runs past both boxes: past its ends, within its own width, what
    // stands out from the art goes, never another piece of lettering
    private fun longColumnEnds(t: Box, px: Int, m: Mask): Mask {
        val xa = maxOf(0, t.left - px)
        val xb = minOf(width, t.right + px)
        val reach = Math.floorDiv(t.height, 6)
        val ends = listOf(
            inPage(Box(xa, maxOf(0, t.top - reach), xb, t.top)),
            inPage(Box(xa, t.bottom, xb, minOf(height, t.bottom + reach))),
        ).filter { it.width > 0 && it.height > 0 }
        if (ends.isEmpty()) return m
        val endsBox = Box.around(ends)
        // An outline passing through is a long ink line across the page; a stray character is not
        val longOnes = (1..ink.parts.size).filter {
            ink.parts[it - 1].box.let { b -> hypot(b.width.toDouble(), b.height.toDouble()) } > 3 * maxOf(10, t.width)
        }.toSet()
        val nearLong = MaskOps.dilate(
            Mask.of(width, height, endsBox.grown(3, within = page)) { ink.label(it) in longOnes },
            7,
        )
        val take = Mask.of(width, height, endsBox) { p ->
            ends.any { has(it, p) } && standsOut[p] && !area[p] && !nearLong[p]
        }
        val parts = MaskOps.components(take, eight = true)
        val touching = MaskOps.dilate(m, 5)
        val hit = mutableSetOf<Int>()
        take.forEachSet { if (touching[it] && parts.label(it) > 0) hit += parts.label(it) }
        if (hit.isEmpty()) return m
        return m + MaskOps.dilate(Mask.of(width, height, take.win) { parts.label(it) in hit }, 7)
    }

    // A bubble the model listed nothing in (its English already clean) can touch this box too: its shape is cut
    // from a point on its blank paper and kept only if compact, as a bubble is and a gutter is not, so its outline is
    // kept like a listed bubble's. The paper's parts are the whole page's, since a part is judged by its whole size
    private fun unlistedBubbles(m: Mask) {
        val grown = MaskOps.dilate(m, 41)
        val paper = blankPaper ?: MaskOps.components(
            Mask.page(width, height, BooleanArray(size) { gray[it] > 200 && labels[it] == 0 }),
            eight = true,
        ).also { blankPaper = it }
        val ring = sortedSetOf<Int>()
        grown.forEachSet { if (!m[it] && labels[it] == 0 && paper.label(it) > 0) ring += paper.label(it) }
        for (j in ring) {
            val part = paper.parts[j - 1]
            if (part.pixels <= 3000 || part.pixels >= QUARTER * size) continue
            val mine = paper.maskOf(j)
            val far = ShapeOps.distance(mine, 5).argmax()!!
            val shape = shapes.cut(part.box, Point(far % width, far / width)).tight()
            val (contours, contourParts) = Contours.outer(shape)
            val big = contours.withIndex().maxWithOrNull(compareBy({ it.value.area }, { it.index }))?.value ?: continue
            if (big.hullArea == 0.0 || big.area / big.hullArea < 0.85 || big.area > QUARTER * size) continue
            // Rounded out: on a smeared scan the shape hugs the lettering's edge, and its band would keep that ink
            val filled = ShapeOps.closeEllipse(Contours.fill(big, contourParts), 41)
            val bg = buildList { mine.forEachSet { add(gray[it]) } }.median()!!
            // A bubble an earlier caption already found adds nothing, so its outline's parts stand
            outlineBand(filled, bg).forEachSet {
                if (!outlineInk[it]) {
                    outlineInk[it] = true
                    outlineParts = null
                }
            }
        }
    }

    /**
     * The ink of a bubble's outline: dark pixels just outside its shape, reaching as far out as the outline does where
     * no lettering is near, since a shape can sit a few pixels inside a thick outline.
     */
    private fun outlineBand(shape: Mask, bg: Double): Mask {
        val over = shape.extent()!!.grown(OUTLINE_REACH + 1, within = page)
        val away = ShapeOps.distanceTo(shape, over, 3)
        // Near-black: a smeared scan's ghost lettering is mid-grey
        val clear = mutableListOf<Double>()
        for (k in away.values.indices) {
            val p = away.at(k)
            val d = away.values[k]
            if (gray[p] < bg - 100 && d > 0 && d <= OUTLINE_REACH && !nearText15[p]) clear += d.toDouble()
        }
        val reach = if (clear.size > 50) {
            minOf(8.0, ShapeOps.percentile(clear.toDoubleArray(), 90.0) + 1)
        } else {
            OUTLINE_BAND / 2.0
        }
        val limit = maxOf(OUTLINE_BAND / 2.0, reach)
        return Mask.of(width, height, over) { away[it] > 0 && away[it] <= limit && gray[it] < bg - 100 }
    }

    /** [m] less every part of [ink] that runs on past it. */
    private fun keepRunningOn(ink: Components, m: Mask): Mask {
        val seen = mutableSetOf<Int>()
        val past = mutableSetOf<Int>()
        m.forEachSet {
            val label = ink.label(it)
            if (label > 0 && seen.add(label) && ink.pixelsOf(label).any { p -> !m[p] }) past += label
        }
        if (past.isEmpty()) return m
        return Mask.of(width, height, m.win) { m[it] && ink.label(it) !in past }
    }

    // On a raw page every detected line near a region is its text, so one a model's short box left out goes too,
    // out to its strokes only: a frame, a border or a kept outline is never the text's
    private fun sweep(regions: List<Region>) {
        for (r in regions) {
            if (r.lettering.isBlank()) continue
            val near = px(r.box).grown(25, within = page)
            val columns = columnsOf(r, linesIn(px(r.box)) - 0)
            val found = sortedSetOf<Int>()
            forEachIn(near) { if (core[it]) found += lines.label(it) }
            for (i in (found + columns).toSortedSet()) {
                if (i == 0) continue
                // More of the box's own text goes whole, as a caption's lines go
                val whole = i in columns && lines.pixelsOf(i).count { !erase[it] } > 20
                if (!whole && lines.pixelsOf(i).count { has(near, it) && !erase[it] } <= 20) continue
                val thick = minOf(line(i).width, line(i).height)
                val k = if (whole) maxOf(5, (thick * 1.5).toInt()) else maxOf(5, (thick * 0.35).toInt() or 1)
                MaskOps.dilate(lines.maskOf(i), k).forEachSet {
                    if ((whole || has(near, it)) && !(borders[it] || outlineInk[it] || keptLines[it]) &&
                        (whole || standsOut[it] || lines.label(it) == i)
                    ) {
                        erase[it] = true
                    }
                }
            }
        }
    }

    // The lines left out of [r]'s text that read as more of it: columns the block rule dropped beside its own, one after
    // another, and a single glyph carried just past the model's box to the head or foot of one
    private fun columnsOf(r: Region, own: Set<Int>): Set<Int> {
        val more = sortedSetOf<Int>()
        fun beside(i: Int) = (own + more).any { j ->
            j != i && sameText(line(i), line(j)) && !crosses(line(i), line(j), nearText7)
        }
        var grew = true
        while (grew) {
            grew = false
            for (i in r.dropped.sorted()) {
                if (i !in own && i !in more && beside(i)) {
                    more += i
                    grew = true
                }
            }
        }
        val model = r.model ?: return more
        for (i in linesIn(model.grown(25, within = page)).sorted()) {
            val b = line(i)
            val glyph = maxOf(b.width, b.height) <= 1.5 * minOf(b.width, b.height)
            if (i != 0 && i !in own && i !in more && glyph && beside(i)) more += i
        }
        return more
    }

    // Each region kept, with its place in [input], by which the lettering reports a cramped one
    private fun filtered(input: List<EraseRegion>): List<Pair<Int, EraseRegion>> {
        // A reader's box held to the page; one of no size in pixels, or wholly off it, has no text to erase
        val regions = input.withIndex()
            .map { (at, it) -> at to it.copy(box = onPage(it.box), letterBox = it.letterBox?.let(::onPage)) }
            .filter { (_, it) -> px(it.box).let { p -> p.right > p.left && p.bottom > p.top } }
        // No original script and only its English again: lettering already in the reader's language (a sign, a "!")
        val kept = regions.filter { (_, it) ->
            MissedText.hasOriginal(it.original) || it.original.isBlank() || bare(it.original) != bare(it.lettering)
        }
        // A model sometimes lists one region twice: the same English over much the same spot keeps only the first
        val once = kept.filterIndexed { k, (_, r) ->
            kept.take(k).none { (_, o) -> o.lettering.trim() == r.lettering.trim() && overlap(o.box, r.box) > 0.5 }
        }
        // A model sometimes repeats a neighbouring region's line at the end of another. A short one is no repeat: "No"
        // ends "I said no", and a bare "..." half the page's lines. Nor is one whose original holds the neighbour's too,
        // since the page says it twice; an unknown original counts as holding it, as a line twice loses no words
        val originals = once.map { bare(it.second.original) }
        val lettering = once.map { it.second.lettering }.toMutableList()
        for (k in once.indices) {
            for (j in once.indices) {
                val e = lettering[k].trim()
                val oe = lettering[j].trim()
                if (j != k && wordsIn(oe) > Lettering.SHORT_WORDS && e.length > oe.length &&
                    e.endsWith(oe, ignoreCase = true) && endsWord(e[e.length - oe.length - 1]) &&
                    originals[k].isNotEmpty() && originals[j] !in originals[k]
                ) {
                    lettering[k] = e.dropLast(oe.length).trimEnd(' ', '.')
                }
            }
        }
        return once.mapIndexed { k, (at, r) -> at to r.copy(lettering = lettering[k]) }
    }

    // Two characters to a word where a script puts no space between them, about a Chinese or Japanese word's length
    private fun wordsIn(line: String) = Lettering.runs(line).sumOf { run ->
        maxOf(1, (run.count(TargetScripts::isUnspaced) + 1) / 2)
    }

    private fun endsWord(c: Char) = !c.isLetterOrDigit() || TargetScripts.isUnspaced(c)

    private fun onPage(b: Box) = Box(
        b.left.coerceIn(0, 1000),
        b.top.coerceIn(0, 1000),
        b.right.coerceIn(0, 1000),
        b.bottom.coerceIn(0, 1000),
    )

    // Drawn lettering's detected lines, those mostly in the reader's box and those it boxed only part of, out to their
    // strokes; a reader's box can run far past its text into a bubble, so it stands in only where it holds no line
    // [others] given only for drawn lettering, whose box may hold part of a longer line; null leaves a box its own lines
    private fun drawnArea(box: Box, others: List<Box>? = null): Box {
        val own = drawnLines(box, others)
        return if (own.isEmpty()) box.grown(5, within = page) else reached(own)
    }

    private fun drawnLines(box: Box, others: List<Box>?) =
        ((1..lines.parts.size).filter { line(it).shareIn(box) > 0.5 } + others?.let { columnLines(box, it) }.orEmpty())
            .distinct()

    // Lines out to their strokes, as the sweep reaches them
    private fun reached(own: List<Int>): Box {
        val reach = own.maxOf { (side(it) * 0.35).toInt() }
        return Box.around(own.map(::line)).grown(maxOf(5, reach), within = page)
    }

    // A drawn region's columns: the thin lines (three times as long as thick) mostly in its box, read whole, and those
    // its box lies mostly on over a glyph (the line's thickness) or more of their length while holding under half of
    // them, a column whose top characters alone the reader boxed. None mostly in another region's box: a blob the
    // detector merged out of a sound effect and dialogue, or a line another region read, is not the drawing's
    private fun columnLines(box: Box, others: List<Box>) = (1..lines.parts.size).filter { i ->
        val l = line(i)
        val along = if (l.height > l.width) -l.gapY(box) else -l.gapX(box)
        maxOf(l.width, l.height) >= 3 * side(i) && others.none { l.shareIn(it) > 0.5 } &&
            (l.shareIn(box) > 0.5 || (box.shareIn(l) > 0.5 && along >= side(i)))
    }

    // A caption line's growth: half again its thickness, its box's short side, or for a slanted line, whose box is
    // well over its strokes, twice its deepest pixel (the spike's float32 arithmetic, so the two grow alike)
    private fun grownBy(i: Int): Int {
        val band = band(i)
        return if (band < SLANTED * side(i)) (band * 1.5f).toInt() else (side(i) * 1.5).toInt()
    }

    private fun side(i: Int) = minOf(line(i).width, line(i).height)

    // A growth as the setting scales it; exactly [n] by default, so a page erases as the recorded pages pin
    private fun grown(n: Int) = if (grow == 1.0) n else maxOf(1, (n * grow).roundToInt())

    // Twice a line's deepest pixel: its strokes' thickness, whatever its box
    private fun band(i: Int) = 2f * ShapeOps.distance(lines.maskOf(i), 5).max()

    // The share of the smaller box the two share
    private fun overlap(a: Box, b: Box) = maxOf(a.shareIn(b), b.shareIn(a))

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
        forEachIn(b) { if (core[it]) found += lines.label(it) }
        return found
    }

    private fun mainBlock(line: Int): Int {
        val counts = HashMap<Int, Int>()
        for (p in lines.pixelsOf(line)) counts.merge(blocks.label(p), 1, Int::plus)
        return counts.entries.sortedBy { it.key }.maxBy { it.value }.key
    }

    private fun edgeGap(a: Box, b: Box) = b.edgeGap(a).toDouble()

    /** Each pixel of [b], its rows and columns sliced as NumPy slices them (a negative index counts back). */
    private inline fun forEachIn(b: Box, action: (Int) -> Unit) {
        for (y in sliced(b.top, b.bottom, height)) for (x in sliced(b.left, b.right, width)) action(y * width + x)
    }

    /** [b] as [forEachIn] walks it: its pixels on the page, a box of no size where it has none. */
    private fun inPage(b: Box): Box {
        val xs = sliced(b.left, b.right, width)
        val ys = sliced(b.top, b.bottom, height)
        return Box(xs.first, ys.first, xs.last + 1, ys.last + 1)
    }

    /** Whether the pixel at page index [p] lies in [b]. */
    private fun has(b: Box, p: Int) = b.holdsIndex(p, width)

    internal companion object {
        private const val EDGE = 4

        // A line whose stroke band is under this share of its box's short side is slanted or curved
        private const val SLANTED = 0.6

        // How far inside a bubble's shape lettering lies, past a frame hugging its edge
        private const val DEEP = 9
        private const val STROKE_LIGHT = 200
        private const val STROKE_DARK = 70
        private const val STROKE_GROW = 3
        private const val STROKE_SHARE = 0.3
        private const val QUARTER = 0.25
        private const val WIPED_WHOLE = 0.75
        private const val EVEN = 12
        private const val EVEN_SHARE = 0.5
        const val OUTLINE_BAND = 7

        // How far out an outline's ink is looked for round a bubble's shape
        private const val OUTLINE_REACH = 12

        // Past the seam's dilation and its neighbour test round a joined bubble's shape
        private const val LOBE_REACH = 8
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
        fun List<Int>.median(): Double? = if (isEmpty()) null else ShapeOps.percentile(toIntArray(), 50.0)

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

/**
 * Whether lines [a] and [b] read as columns (or lines) of one text: parallel, alongside for most of the shorter, and
 * within three times the thinner's thickness, or a single glyph within three of the line's.
 */
internal fun sameText(a: Box, b: Box): Boolean {
    // A single glyph, no longer than one and a half times its thickness, runs either way
    val aGlyph = maxOf(a.width, a.height) <= 1.5 * minOf(a.width, a.height)
    val bGlyph = maxOf(b.width, b.height) <= 1.5 * minOf(b.width, b.height)
    val tall = if (aGlyph) b.height > b.width else a.height > a.width
    if (!aGlyph && !bGlyph && tall != (b.height > b.width)) return false
    val along = if (tall) -a.gapY(b) else -a.gapX(b)
    val across = if (tall) a.gapX(b) else a.gapY(b)
    val short = if (tall) minOf(a.height, b.height) else minOf(a.width, b.width)
    // A glyph is held to the column's width, two lines to the thinner one's
    val thick = when {
        aGlyph || bGlyph -> if (tall) maxOf(a.width, b.width) else maxOf(a.height, b.height)
        else -> if (tall) minOf(a.width, b.width) else minOf(a.height, b.height)
    }
    return along >= 0.8 * short && across <= 3 * thick
}
