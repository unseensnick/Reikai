package reikai.translate.page.fill

import reikai.translate.page.image.BLUE
import reikai.translate.page.image.Box
import reikai.translate.page.image.Components
import reikai.translate.page.image.GREEN
import reikai.translate.page.image.Inpaint
import reikai.translate.page.image.Mask
import reikai.translate.page.image.MaskOps
import reikai.translate.page.image.RED
import reikai.translate.page.image.Raster
import reikai.translate.page.image.ShapeOps
import reikai.translate.page.image.Smooth
import reikai.translate.page.image.plane
import reikai.translate.page.image.resizeArea
import reikai.translate.page.image.resizeCubic
import kotlin.math.abs

/** Draws the art back into a hole on a patch of red, green and blue planes (0 to 255): LaMa, or a test's stand-in. */
fun interface Inpainter {
    fun fill(planes: Array<IntArray>, hole: BooleanArray, width: Int, height: Int): Array<IntArray>
}

/**
 * Fills what the erase took off a page, cheapest way first, so the slow model sees the fewest pixels: bubble paper
 * from the bubble's own paper, a hole ringed by plain paper from that paper, the thin strip along an outline by
 * classic inpainting, and only what is left by the [inpainter], on patches fitted to their holes. The rules and their
 * reasons: `docs/dev/subsystems/manga-page-translation.md`.
 */
class PageFill(private val inpainter: Inpainter) {

    /**
     * [page] with [erase] filled; [labels] are the erase's bubbles, 0 off them, and [wiped] the paper's grey of each
     * bubble the erase wiped all but edge to edge.
     */
    fun run(page: Raster, erase: BooleanArray, labels: IntArray, wiped: Map<Int, Int>): Raster {
        val work = Work(page, erase, labels, wiped)
        work.bubblePaper()
        work.plainHoles()
        work.strips()
        work.patches(inpainter)
        return work.raster()
    }

    /** A page part-way through the fill: its planes so far and the hole still left, stage by stage. */
    internal class Work(
        page: Raster,
        erase: BooleanArray,
        private val labels: IntArray,
        private val wiped: Map<Int, Int>,
    ) {
        val width = page.width
        val height = page.height
        private val bounds = Box(0, 0, width, height)
        private val gray = page.gray()
        private val bubbles = Mask.page(width, height, BooleanArray(labels.size) { labels[it] != 0 })
        private val original = Array(3) { page.plane(SHIFTS[it]) }
        val planes = Array(3) { original[it].copyOf() }
        val hole = erase.copyOf()

        fun raster() = Raster(
            width,
            height,
            IntArray(width * height) {
                ALPHA or (planes[0][it] shl SHIFTS[0]) or (planes[1][it] shl SHIFTS[1]) or (planes[2][it] shl SHIFTS[2])
            },
        )

        /**
         * Erased bubble paper, from the bubble's untouched paper blended wide. Paper too deep in a large erased block to
         * reach enough of it stays a hole, as LaMa redraws a shape leaked onto art better than a flat blend.
         */
        fun bubblePaper() {
            val inner = ShapeOps.erode(bubbles, 5)
            val nearHole = MaskOps.dilate(Mask.page(width, height, hole), 5)
            val candidates = Mask.of(width, height, inner.win) { inner[it] && hole[it] }
            // Bubble by bubble: one box round them all would blur the whole page between them
            for (part in MaskOps.components(candidates, eight = true).parts) {
                blendInto(part.box, PAPER_SIGMA, PAPER_REACH, { if (inner[it] && !nearHole[it]) 1f else 0f }) {
                    inner[it] && hole[it]
                }
            }
            // A bubble the erase wiped all but edge to edge keeps too little untouched paper in reach, and LaMa paints it
            // from the art past its outline (a grey smear on an aged page's balloon): its own paper between the glyphs
            // fills it instead, the pixels within TONE of the paper's grey the erase measured
            if (wiped.isEmpty()) return
            val left = Mask.of(width, height, inner.win) { inner[it] && hole[it] && labels[it] in wiped }
            for (part in MaskOps.components(left, eight = true).parts) {
                val held = (0 until part.box.area).map { labels[at(part.box, it)] }.filter { it in wiped }.distinct()
                for (bubble in held) {
                    val tone = wiped.getValue(bubble)
                    val weight = { p: Int ->
                        if (inner[p] && labels[p] == bubble && abs(gray[p] - tone) <= TONE) 1f else 0f
                    }
                    blendInto(part.box, PAPER_SIGMA, PAPER_REACH, weight) { left[it] && labels[it] == bubble }
                }
            }
        }

        /**
         * A hole ringed almost wholly by plain paper is paper too (a caption in a bubble open at a panel's edge), filled
         * from that paper, unless a line runs into it, which only LaMa draws back as a line.
         */
        fun plainHoles() {
            val holes = MaskOps.components(Mask.page(width, height, hole), eight = true)
            for ((i, part) in holes.parts.withIndex()) {
                val label = i + 1
                val near = part.box.grown(RING_OUTER / 2, within = bounds)
                // On the ring's own grid, its edge taken for the page's, as the spike cut it
                val mine = Mask.page(
                    near.width,
                    near.height,
                    BooleanArray(near.area) {
                        holes.label(at(near, it)) ==
                            label
                    },
                )
                val outer = MaskOps.dilate(mine, RING_OUTER)
                val inner = MaskOps.dilate(mine, RING_INNER)
                val ring = IntArray(near.area) { if (outer[it] && !inner[it] && !hole[at(near, it)]) 1 else 0 }
                val values = IntArray(ring.sum()).also { v ->
                    var n = 0
                    for (k in ring.indices) if (ring[k] == 1) v[n++] = gray[at(near, k)]
                }
                if (values.size < RING_MIN) continue
                val median = ShapeOps.percentile(values, 50.0)
                val alike = values.count { abs(it - median) < ALIKE }
                if (median <= PLAIN || alike.toDouble() / values.size <= PLAIN_SHARE ||
                    values.count { it < median - INK } >= INK_MAX
                ) {
                    continue
                }
                val weight = { p: Int ->
                    val x = p % width - near.left
                    val y = p / width - near.top
                    val onRing = x in 0 until near.width && y in 0 until near.height && ring[y * near.width + x] == 1
                    if (onRing && abs(gray[p] - median) < ALIKE) 1f else 0f
                }
                blendInto(part.box, RING_SIGMA, RING_REACH, weight) { holes.label(it) == label }
            }
        }

        /**
         * The thin strip between a bubble's paper and its outline, by classic inpainting, which carries the neighbours
         * across a couple of pixels well and fast. A wide piece (a caption crossing the edge) or one touching a hole
         * LaMa takes stays with LaMa, which can carry an outline through.
         */
        fun strips() {
            val edge = MaskOps.dilate(bubbles, 3)
            val strip = Mask.of(width, height, edge.win) { hole[it] && edge[it] }
            val parts = MaskOps.components(strip, eight = true)
            val depth = ShapeOps.distance(strip, 3)
            // Read only at the strip, which it reaches a pixel round
            val nearHole = MaskOps.dilate(
                Mask.of(width, height, strip.win.grown(2, within = bounds)) { hole[it] && !strip[it] },
                3,
            )
            val thick = BooleanArray(parts.parts.size + 1)
            strip.forEachSet { p ->
                val label = parts.label(p)
                if (label != 0 && (depth[p] > STRIP_DEPTH || nearHole[p])) thick[label] = true
            }
            val thin = Mask.of(width, height, strip.win) { parts.label(it) != 0 && !thick[parts.label(it)] }
            if (thin.isEmpty()) return
            Inpaint.telea(planes, thin.toPage(), width, height, TELEA_RADIUS)
            thin.forEachSet { hole[it] = false }
        }

        /**
         * What is left, by [inpainter] on patches: nearby holes share one, each cut to its holes and [CONTEXT] of the
         * drawing around them and read at its own size; holes too big for one [PATCH] are read scaled down to it.
         */
        fun patches(inpainter: Inpainter) {
            val grown = MaskOps.components(MaskOps.dilate(Mask.page(width, height, hole), 9), eight = true)
            val groups = mutableListOf<Group>()
            val order = grown.parts.indices.sortedByDescending { grown.parts[it].box.area }
            for (i in order) {
                val b = grown.parts[i].box
                val joined = groups.firstOrNull { g ->
                    maxOf(g.right, b.right) - minOf(g.left, b.left) <= SPAN &&
                        maxOf(g.bottom, b.bottom) - minOf(g.top, b.top) <= SPAN
                }
                if (joined == null) {
                    groups += Group(b.left, b.top, b.right, b.bottom, mutableSetOf(i + 1))
                } else {
                    joined.left = minOf(joined.left, b.left)
                    joined.top = minOf(joined.top, b.top)
                    joined.right = maxOf(joined.right, b.right)
                    joined.bottom = maxOf(joined.bottom, b.bottom)
                    joined.labels += i + 1
                }
            }
            for (g in groups) patch(g, grown, inpainter)
        }

        private fun patch(g: Group, grown: Components, inpainter: Inpainter) {
            val cx = (g.left + g.right) / 2
            val cy = (g.top + g.bottom) / 2
            val span = maxOf(g.right - g.left, g.bottom - g.top)
            val (pw, ph) = if (span <= SPAN) {
                listOf(g.right - g.left, g.bottom - g.top).map {
                    minOf(PATCH, maxOf(MIN_SIDE, ceil32(it + 2 * CONTEXT)))
                }
            } else {
                val side = maxOf(PATCH, (span * PATCH.toDouble() / SPAN).toInt())
                listOf(side, side)
            }
            val left = minOf(maxOf(0, cx - pw / 2), maxOf(0, width - pw))
            val top = minOf(maxOf(0, cy - ph / 2), maxOf(0, height - ph))
            val crop = Box(left, top, minOf(width, left + pw), minOf(height, top + ph))
            val (mw, mh) = if (pw <= PATCH && ph <= PATCH) listOf(pw, ph) else listOf(PATCH, PATCH)
            val cw = crop.width
            val ch = crop.height
            val mine = BooleanArray(crop.area) {
                val p = at(crop, it)
                hole[p] && grown.label(p) in g.labels
            }
            val image = Array(3) { c -> resizeArea(IntArray(crop.area) { planes[c][at(crop, it)] }, cw, ch, mw, mh) }
            val mask = MaskOps.dilate(Mask.page(mw, mh, MaskOps.resizeNearest(mine, cw, ch, mw, mh)), 3).toPage()
            val drawn = resizeCubic(inpainter.fill(image, mask, mw, mh), mw, mh, cw, ch)
            for (k in mine.indices) {
                if (mine[k]) for (c in 0 until 3) planes[c][at(crop, k)] = drawn[c][k]
            }
        }

        /**
         * Each pixel of [region] that [target] picks, as the page's original planes under [weight] blurred by [sigma], over
         * the blurred weight, where that passes [reach]: a hole blended from the pixels [weight] marks. Only [region] and
         * the blur's reach around it are computed, the window clipped where the page ends so the blur reflects there.
         */
        private fun blendInto(
            region: Box,
            sigma: Double,
            reach: Float,
            weight: (Int) -> Float,
            target: (Int) -> Boolean,
        ) {
            val r = (Math.rint(sigma * 8 + 1).toInt() or 1) / 2
            val window = region.grown(r, within = bounds)
            val inWindow = Box(
                region.left - window.left,
                region.top - window.top,
                region.right - window.left,
                region.bottom - window.top,
            )
            val localWeight = FloatArray(window.area) { weight(at(window, it)) }
            val total = Smooth.gaussian(localWeight, window.width, window.height, sigma, inWindow)
            val blended = Array(3) { c ->
                val plane = FloatArray(window.area) { original[c][at(window, it)] * localWeight[it] }
                Smooth.gaussian(plane, window.width, window.height, sigma, inWindow)
            }
            for (k in 0 until region.area) {
                val p = at(region, k)
                if (!target(p) || total[k] <= reach) continue
                val share = maxOf(total[k], FLOOR)
                for (c in 0 until 3) planes[c][p] = (blended[c][k] / share).coerceIn(0f, 255f).toInt()
                hole[p] = false
            }
        }

        /** The page index of a box's [k]th pixel. */
        private fun at(box: Box, k: Int) = box.pageIndex(k, width)
    }

    private class Group(var left: Int, var top: Int, var right: Int, var bottom: Int, val labels: MutableSet<Int>)

    private companion object {
        val SHIFTS = intArrayOf(RED, GREEN, BLUE)
        const val ALPHA = 0xFF shl 24

        // Bubble paper: blended wide, and only where enough untouched paper is in reach
        const val PAPER_SIGMA = 25.0
        const val PAPER_REACH = 0.02f
        const val FLOOR = 1e-3f

        // A bubble wiped all but edge to edge is filled from the pixels this close to its paper's grey
        const val TONE = 12

        // A hole ringed by plain paper: the ring 2 to 5 px out, light, even, and no line crossing it
        const val RING_OUTER = 11
        const val RING_INNER = 3
        const val RING_MIN = 50
        const val PLAIN = 170.0
        const val ALIKE = 25.0
        const val PLAIN_SHARE = 0.8
        const val INK = 80.0
        const val INK_MAX = 3
        const val RING_SIGMA = 15.0
        const val RING_REACH = 0.01f

        // Outline strips: no wider than this from their middle to an edge
        const val STRIP_DEPTH = 3f
        const val TELEA_RADIUS = 3

        // LaMa's patches: 512 at most, holes grouped within it less a 48 px margin each side, 96 px of drawing around
        const val PATCH = 512
        const val SPAN = PATCH - 2 * 48
        const val CONTEXT = 96
        const val MIN_SIDE = 128

        fun ceil32(v: Int) = (v + 31) / 32 * 32
    }
}
