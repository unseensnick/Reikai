package reikai.translate.page.erase

import reikai.translate.page.image.Box
import reikai.translate.page.image.Mask
import reikai.translate.page.image.MaskOps
import reikai.translate.page.image.Point
import reikai.translate.page.image.ShapeOps

/**
 * Bubble shapes from the detected [bubbles] on a [width] by [height] page of [gray] levels, its detected [text] lines
 * marked: a bubble's paper, filled from the point asked about (or the box's middle) to the ink round it, its lettering's
 * holes filled but a drawing in it left out, and grown onto the outline's inner edge, so the erase's bubble rules see a
 * bubble's paper and its rim as they were measured on. A box of text [onArt] gives a balloon's shape only where ink
 * closes its paper in. The rules and the measurements: `docs/dev/subsystems/manga-page-translation.md`.
 */
class BubbleShapes(
    private val gray: IntArray,
    private val text: BooleanArray,
    private val width: Int,
    private val height: Int,
    private val bubbles: List<Box>,
    private val onArt: List<Box>,
) : Segmenter {

    override val leavesDrawings = true

    /**
     * The bubble holding [point], or [box]'s middle where there is none, the smallest of several. Where no bubble was
     * detected, a balloon closed in ink in a box of text on the art; failing that, a point gives nothing, and a box only
     * flat white paper (a caption's frame on the art, even one open on a side): filled as a bubble's shaded paper is,
     * light art (a shirt behind outlined lettering) was taken for a bubble and painted flat, where without a shape the
     * erase takes the lettering as text on the art and redraws the art.
     */
    override fun cut(box: Box, point: Point?): Mask {
        val x = xOf(box, point)
        val y = yOf(box, point)
        val bubble = bubbleAt(x, y)
        if (bubble == null) {
            framed(x, y)?.let { return it }
            if (point != null) return Mask.empty(width, height)
            return paper(box, x, y, BOX_MARGIN, FLAT_SPREAD, WHITE_PAPER, bubble = false)
        }
        // A detected box can sit just inside its bubble's outline, so the paper is looked for a little past it
        val margin = maxOf(MIN_MARGIN, (MARGIN * maxOf(bubble.width, bubble.height)).toInt())
        val own = paper(bubble, x, y, margin, PAPER_SPREAD, DARKEST_PAPER, bubble = true)
        // Two balloons joined with no outline between them are one paper, which runs on into the other balloon until the
        // window cuts it off: past its own box, the paper in another detected bubble's box is that one's
        // A balloon drawn inside this one, or this one inside it, is no neighbour: its ring lies in the other's box
        val others = bubbles.filter { !it.nests(bubble) }
        val split = Mask.of(width, height, own.win) { p ->
            own[p] && (bubble.holds(p) || others.none { it.holds(p) })
        }
        return MaskOps.dilate(split, RIM)
    }

    override fun found(box: Box, point: Point?): Boolean {
        val x = xOf(box, point)
        val y = yOf(box, point)
        return bubbleAt(x, y) != null || framed(x, y) != null
    }

    private fun xOf(box: Box, point: Point?) = (point?.x ?: ((box.left + box.right) / 2)).coerceIn(0, width - 1)

    private fun yOf(box: Box, point: Point?) = (point?.y ?: ((box.top + box.bottom) / 2)).coerceIn(0, height - 1)

    private fun bubbleAt(x: Int, y: Int) =
        bubbles.filter { x >= it.left && x < it.right && y >= it.top && y < it.bottom }.minByOrNull { it.area }

    /**
     * The balloon round (x, y) in the smallest box of text on the art holding it, where its paper closes before the
     * window's edge: the detector calls an aged page's yellowed balloons text on the art, never bubbles. A column on the
     * open page margin, whose paper runs on to the window's edge, gets none, so it stays a caption.
     */
    private fun framed(x: Int, y: Int): Mask? {
        val box = onArt.filter { x >= it.left && x < it.right && y >= it.top && y < it.bottom }.minByOrNull { it.area }
            ?: return null
        val margin = maxOf(MIN_MARGIN, (MARGIN * maxOf(box.width, box.height)).toInt())
        val paper = paper(box, x, y, margin, PAPER_SPREAD, DARKEST_PAPER, bubble = true)
        // A tail can open the paper onto light art: cut where it narrows to a neck, as the erase cuts a leak
        val body = MaskOps.components(ShapeOps.erode(paper, NECK), eight = false)
        val k = body.label(y * width + x)
        if (k == 0) return null
        val core = MaskOps.dilate(body.maskOf(k), NECK)
        val own = Mask.of(width, height, paper.win) { paper[it] && core[it] }
        val at = own.extent() ?: return null
        val win = own.win
        if (at.left <= win.left || at.top <= win.top || at.right >= win.right || at.bottom >= win.bottom) return null
        // A light edge round lettering on dark art closes too, but holds no paper clear of its text
        if (ShapeOps.erode(Mask.of(width, height, own.win) { own[it] && !text[it] }, NECK).isEmpty()) return null
        return MaskOps.dilate(own, RIM)
    }
    private fun Box.nests(o: Box) = (left <= o.left && top <= o.top && right >= o.right && bottom >= o.bottom) ||
        (o.left <= left && o.top <= top && o.right >= right && o.bottom >= bottom)

    private fun Box.holds(p: Int) =
        p % this@BubbleShapes.width in left until right && p / this@BubbleShapes.width in top until bottom

    /**
     * The paper within [spread] grey levels of the brightest pixel near (x, y), joined to it within [around] grown by
     * [margin], with its holes; nothing where that pixel is darker than [minBrightness]. A [bubble]'s paper leaves out
     * what leaks past a dashed outline, and a drawing in it.
     */
    private fun paper(
        around: Box,
        x: Int,
        y: Int,
        margin: Int,
        spread: Int,
        minBrightness: Int,
        bubble: Boolean,
    ): Mask {
        val win = Box(
            maxOf(0, around.left - margin),
            maxOf(0, around.top - margin),
            minOf(width, around.right + margin),
            minOf(height, around.bottom + margin),
        )
        if (win.width <= 0 || win.height <= 0) return Mask.empty(width, height)
        val w = win.width
        val h = win.height
        fun g(k: Int) = gray[(win.top + k / w) * width + win.left + k % w]
        // The point can fall on a glyph, so the fill starts from the brightest pixel near it
        val cx = x.coerceIn(win.left, win.right - 1) - win.left
        val cy = y.coerceIn(win.top, win.bottom - 1) - win.top
        var seed = cy * w + cx
        for (dy in -SEED_REACH..SEED_REACH) {
            for (dx in -SEED_REACH..SEED_REACH) {
                val sx = cx + dx
                val sy = cy + dy
                if (sx in 0 until w && sy in 0 until h && g(sy * w + sx) > g(seed)) seed = sy * w + sx
            }
        }
        if (g(seed) < minBrightness) return Mask.empty(width, height)
        val level = maxOf(DARKEST_PAPER, g(seed) - spread)
        fun isText(k: Int) = text[(win.top + k / w) * width + win.left + k % w]
        val reach = BooleanArray(w * h)
        fill(w, h, reach, intArrayOf(seed)) { g(it) >= level }
        val inside = if (bubble) sealed(reach, w, h, ::isText) else reach
        // What the window's edge reaches round the paper is outside; everything else, the lettering included, is in
        val outside = BooleanArray(w * h)
        val edge = IntArray(2 * (w + h))
        var n = 0
        for (k in 0 until w * h) {
            val ex = k % w
            val ey = k / w
            if ((ex == 0 || ey == 0 || ex == w - 1 || ey == h - 1) && !inside[k]) edge[n++] = k
        }
        fill(w, h, outside, edge.copyOf(n)) { !inside[it] }
        val shape = BooleanArray(w * h) { !outside[it] }
        // A drawing in the bubble (a small figure, an icon) is a hole that holds no text, a quarter of the bubble's shorter
        // side or more each way, far larger than a glyph the text detector missed: left out, it is kept and lettered round
        if (bubble) {
            val holes = MaskOps.components(
                Mask.page(
                    w,
                    h,
                    BooleanArray(w * h) {
                        shape[it] && !inside[it]
                    },
                ),
                eight = false,
            )
            val least = minOf(around.width, around.height) / DRAWING
            for ((i, part) in holes.parts.withIndex()) {
                if (part.box.width < least || part.box.height < least) continue
                val pixels = holes.pixelsOf(i + 1)
                if (pixels.none(::isText)) pixels.forEach { shape[it] = false }
            }
        }
        return Mask(width, height, win, shape)
    }

    /**
     * [reach] less the paper past a dashed outline: ink that is not text grown by half [GAP] closes the dashes' gaps, and
     * a piece of paper that cuts off, running out to the window's edge and under a quarter of the largest, goes, as
     * far as the ink was grown round it but not what borders a piece kept. Text is never grown: lettering near a
     * caption's frame would cut its paper into strips out to the window's edge.
     */
    private fun sealed(reach: BooleanArray, w: Int, h: Int, isText: (Int) -> Boolean): BooleanArray {
        val walled = MaskOps.dilateWhole(BooleanArray(w * h) { !reach[it] && !isText(it) }, w, h, GAP, GAP)
        val pieces = MaskOps.components(
            Mask.page(
                w,
                h,
                BooleanArray(w * h) {
                    reach[it] && !walled[it]
                },
            ),
            eight = false,
        )
        val largest = pieces.parts.maxOfOrNull { it.pixels } ?: 0
        val leaked = BooleanArray(pieces.parts.size + 1)
        pieces.parts.forEachIndexed { i, part ->
            val b = part.box
            leaked[i + 1] = (b.left == 0 || b.top == 0 || b.right == w || b.bottom == h) && part.pixels * LEAK < largest
        }
        if (leaked.none { it }) return reach
        fun near(leak: Boolean) = MaskOps.dilateWhole(
            BooleanArray(w * h) { pieces.label(it) != 0 && leaked[pieces.label(it)] == leak },
            w,
            h,
            GAP,
            GAP,
        )
        val out = near(true)
        val kept = near(false)
        return BooleanArray(w * h) { reach[it] && !(out[it] && !kept[it]) }
    }

    // Marks every pixel 4-joined to [seeds] that [joins] takes, on a [w] by [h] window
    private fun fill(w: Int, h: Int, marked: BooleanArray, seeds: IntArray, joins: (Int) -> Boolean) {
        val stack = IntArray(w * h)
        var n = 0
        for (s in seeds) {
            marked[s] = true
            stack[n++] = s
        }
        fun visit(next: Int) {
            if (!marked[next] && joins(next)) {
                marked[next] = true
                stack[n++] = next
            }
        }
        while (n > 0) {
            val k = stack[--n]
            val kx = k % w
            val ky = k / w
            if (kx > 0) visit(k - 1)
            if (kx < w - 1) visit(k + 1)
            if (ky > 0) visit(k - w)
            if (ky < h - 1) visit(k + w)
        }
    }

    private companion object {
        // Measured on the recorded raw pages against SAM's masks (manga-page-translation.md, "A bubble's shape")
        const val MARGIN = 0.06
        const val MIN_MARGIN = 6

        // A kernel's width, as MaskOps.dilate takes it: about two pixels onto the outline
        const val RIM = 4

        // A kernel's width: closes a dashed outline's gaps, about 5 px on a page read 1447 px wide
        const val GAP = 7

        // A kernel's width: the narrowest neck a text-on-art balloon's paper keeps past its outline
        const val NECK = 7

        // Shares: a leaked piece under a quarter of the largest, a drawing a quarter of its bubble's shorter side
        const val LEAK = 4
        const val DRAWING = 4
        const val SEED_REACH = 15
        const val DARKEST_PAPER = 120
        const val PAPER_SPREAD = 60
        const val BOX_MARGIN = 2
        const val FLAT_SPREAD = 15
        const val WHITE_PAPER = 240
    }
}
