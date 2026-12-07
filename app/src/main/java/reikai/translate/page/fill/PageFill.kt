package reikai.translate.page.fill

import reikai.translate.page.image.Box
import reikai.translate.page.image.Inpaint
import reikai.translate.page.image.MaskOps
import reikai.translate.page.image.Raster
import reikai.translate.page.image.ShapeOps
import reikai.translate.page.image.Smooth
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
 * reasons: `docs/dev/plans/translation-rework.md`.
 */
class PageFill(private val inpainter: Inpainter) {

    /** [page] with [erase] filled; [labels] are the erase's bubbles, 0 off them. */
    fun run(page: Raster, erase: BooleanArray, labels: IntArray): Raster {
        val work = Work(page, erase, labels)
        work.bubblePaper()
        work.plainHoles()
        work.strips()
        work.patches(inpainter)
        return work.raster()
    }

    /** A page part-way through the fill: its planes so far and the hole still left, stage by stage. */
    internal class Work(page: Raster, erase: BooleanArray, labels: IntArray) {
        val width = page.width
        val height = page.height
        private val gray = page.gray()
        private val bubbles = BooleanArray(labels.size) { labels[it] != 0 }
        private val original = Array(3) { c -> IntArray(page.argb.size) { page.argb[it] shr SHIFTS[c] and 0xFF } }
        val planes = Array(3) { original[it].copyOf() }
        val hole = erase.copyOf()

        fun raster() = Raster(
            width,
            height,
            IntArray(width * height) {
                ALPHA or (planes[0][it] shl 16) or (planes[1][it] shl 8) or planes[2][it]
            },
        )

        /**
         * Erased bubble paper, from the bubble's untouched paper blended wide. Paper too deep in a large erased block to
         * reach enough of it stays a hole, as LaMa redraws a shape leaked onto art better than a flat blend.
         */
        fun bubblePaper() {
            val inner = ShapeOps.erode(bubbles, width, height, 5)
            val nearHole = MaskOps.dilate(hole, width, height, 5)
            val region = boxOf(BooleanArray(width * height) { inner[it] && hole[it] }) ?: return
            blendInto(region, PAPER_SIGMA, PAPER_REACH, {
                if (inner[it] &&
                    !nearHole[it]
                ) {
                    1f
                } else {
                    0f
                }
            }) { inner[it] && hole[it] }
        }

        /**
         * A hole ringed almost wholly by plain paper is paper too (a caption in a bubble open at a panel's edge), filled
         * from that paper, unless a line runs into it, which only LaMa draws back as a line.
         */
        fun plainHoles() {
            val holes = MaskOps.components(hole, width, height, eight = true)
            for ((i, part) in holes.parts.withIndex()) {
                val label = i + 1
                val near = grow(part.box, RING_OUTER / 2)
                val mine = BooleanArray(near.area) { holes.labels[at(near, it)] == label }
                val outer = MaskOps.dilate(mine, near.width, near.height, RING_OUTER)
                val inner = MaskOps.dilate(mine, near.width, near.height, RING_INNER)
                val ring = IntArray(near.area) { if (outer[it] && !inner[it] && !hole[at(near, it)]) 1 else 0 }
                val values = IntArray(ring.sum()).also { v ->
                    var n = 0
                    for (k in ring.indices) if (ring[k] == 1) v[n++] = gray[at(near, k)]
                }
                if (values.size < RING_MIN) continue
                val median = median(values)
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
                blendInto(part.box, RING_SIGMA, RING_REACH, weight) { holes.labels[it] == label }
            }
        }

        /**
         * The thin strip between a bubble's paper and its outline, by classic inpainting, which carries the neighbours
         * across a couple of pixels well and fast. A wide piece (a caption crossing the edge) or one touching a hole
         * LaMa takes stays with LaMa, which can carry an outline through.
         */
        fun strips() {
            val edge = MaskOps.dilate(bubbles, width, height, 3)
            val strip = BooleanArray(width * height) { hole[it] && edge[it] }
            val parts = MaskOps.components(strip, width, height, eight = true)
            val depth = ShapeOps.distance(strip, width, height, 3)
            val nearHole = MaskOps.dilate(BooleanArray(width * height) { hole[it] && !strip[it] }, width, height, 3)
            val thick = BooleanArray(parts.parts.size + 1)
            for (p in strip.indices) {
                val label = parts.labels[p]
                if (label != 0 && (depth[p] > STRIP_DEPTH || nearHole[p])) thick[label] = true
            }
            val thin = BooleanArray(width * height) { parts.labels[it] != 0 && !thick[parts.labels[it]] }
            if (thin.none { it }) return
            Inpaint.telea(planes, thin, width, height, TELEA_RADIUS)
            for (p in thin.indices) if (thin[p]) hole[p] = false
        }

        /**
         * What is left, by [inpainter] on patches: nearby holes share one, each cut to its holes and a margin of the
         * drawing around them and read at half size, which kept white from bleeding in past a panel's border.
         */
        fun patches(inpainter: Inpainter) {
            val grown = MaskOps.components(MaskOps.dilate(hole, width, height, 9), width, height, eight = true)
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
            for (g in groups) patch(g, grown.labels, inpainter)
        }

        private fun patch(g: Group, grownLabels: IntArray, inpainter: Inpainter) {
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
            val (mw, mh) = if (pw <= PATCH && ph <= PATCH) {
                listOf(pw, ph).map { minOf(PATCH, maxOf(MIN_READ, ceil32((it * READ_SCALE).toInt()))) }
            } else {
                listOf(PATCH, PATCH)
            }
            val cw = crop.width
            val ch = crop.height
            val mine = BooleanArray(crop.area) {
                val p = at(crop, it)
                hole[p] && grownLabels[p] in g.labels
            }
            val image = Array(3) { c -> resizeArea(IntArray(crop.area) { planes[c][at(crop, it)] }, cw, ch, mw, mh) }
            val mask = MaskOps.dilate(MaskOps.resizeNearest(mine, cw, ch, mw, mh), mw, mh, 3)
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
            val window = grow(region, r)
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
        private fun at(box: Box, k: Int) = (box.top + k / box.width) * width + box.left + k % box.width

        private fun grow(box: Box, by: Int) =
            Box(
                maxOf(0, box.left - by),
                maxOf(0, box.top - by),
                minOf(width, box.right + by),
                minOf(
                    height,
                    box.bottom + by,
                ),
            )

        private fun boxOf(mask: BooleanArray): Box? {
            var left = width
            var top = height
            var right = -1
            var bottom = -1
            for (p in mask.indices) {
                if (!mask[p]) continue
                val x = p % width
                val y = p / width
                left = minOf(left, x)
                right = maxOf(right, x)
                top = minOf(top, y)
                bottom = maxOf(bottom, y)
            }
            return if (right < 0) null else Box(left, top, right + 1, bottom + 1)
        }
    }

    private class Group(var left: Int, var top: Int, var right: Int, var bottom: Int, val labels: MutableSet<Int>)

    private companion object {
        val SHIFTS = intArrayOf(16, 8, 0)
        const val ALPHA = 0xFF shl 24

        // Bubble paper: blended wide, and only where enough untouched paper is in reach
        const val PAPER_SIGMA = 25.0
        const val PAPER_REACH = 0.02f
        const val FLOOR = 1e-3f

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
        const val MIN_READ = 64
        const val READ_SCALE = 0.5

        fun ceil32(v: Int) = (v + 31) / 32 * 32

        /** NumPy's median: the middle value, or the mean of the two middle ones. */
        fun median(values: IntArray): Double {
            val sorted = values.sorted()
            val mid = sorted.size / 2
            return if (sorted.size % 2 == 1) sorted[mid].toDouble() else (sorted[mid - 1] + sorted[mid]) / 2.0
        }
    }
}
