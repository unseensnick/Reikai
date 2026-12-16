package reikai.translate.page.erase

import reikai.translate.page.image.Box
import reikai.translate.page.image.Mask
import reikai.translate.page.image.MaskOps
import reikai.translate.page.image.Point

/**
 * Bubble shapes from the detected [bubbles] on a [width] by [height] page of [gray] levels: a bubble's paper, filled
 * from the point asked about (or the box's middle) to the ink round it, its lettering's holes filled, and grown onto
 * the outline's inner edge, so the erase's bubble rules see a bubble's paper and its rim as they were measured on. The rules and the
 * measurements: `docs/dev/subsystems/manga-page-translation.md`.
 */
class BubbleShapes(
    private val gray: IntArray,
    private val width: Int,
    private val height: Int,
    private val bubbles: List<Box>,
) : Segmenter {

    /**
     * The bubble holding [point], or [box]'s middle where there is none, the smallest of several. Where no bubble was
     * detected, a point gives nothing, and a box only flat white paper (a caption's frame on the art, even one open on a
     * side): filled as a bubble's shaded paper is, light art (a shirt behind outlined lettering) was taken for a bubble
     * and painted flat, where without a shape the erase takes the lettering as text on the art and redraws the art.
     */
    override fun cut(box: Box, point: Point?): Mask {
        val x = (point?.x ?: ((box.left + box.right) / 2)).coerceIn(0, width - 1)
        val y = (point?.y ?: ((box.top + box.bottom) / 2)).coerceIn(0, height - 1)
        val bubble = bubbles.filter {
            x >= it.left && x < it.right && y >= it.top && y < it.bottom
        }.minByOrNull { it.area }
        if (bubble == null) {
            if (point != null) return Mask.empty(width, height)
            return paper(box, x, y, BOX_MARGIN, FLAT_SPREAD, WHITE_PAPER)
        }
        // A detected box can sit just inside its bubble's outline, so the paper is looked for a little past it
        val margin = maxOf(MIN_MARGIN, (MARGIN * maxOf(bubble.width, bubble.height)).toInt())
        return MaskOps.dilate(paper(bubble, x, y, margin, PAPER_SPREAD, DARKEST_PAPER), RIM)
    }

    /**
     * The paper within [spread] grey levels of the brightest pixel near (x, y), joined to it within [around] grown by
     * [margin], with its holes; nothing where that pixel is darker than [minBrightness].
     */
    private fun paper(around: Box, x: Int, y: Int, margin: Int, spread: Int, minBrightness: Int): Mask {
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
        val inside = BooleanArray(w * h)
        fill(w, h, inside, intArrayOf(seed)) { g(it) >= level }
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
        return Mask(width, height, win, BooleanArray(w * h) { !outside[it] })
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
        const val SEED_REACH = 15
        const val DARKEST_PAPER = 120
        const val PAPER_SPREAD = 60
        const val BOX_MARGIN = 2
        const val FLAT_SPREAD = 15
        const val WHITE_PAPER = 240
    }
}
