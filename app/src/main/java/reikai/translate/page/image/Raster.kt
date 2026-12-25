package reikai.translate.page.image

import kotlin.math.floor

/** A page's pixels as 0xAARRGGBB, row by row, kept apart from Android's bitmap so the page rules run on the JVM. */
class Raster(val width: Int, val height: Int, val argb: IntArray) {
    init {
        require(argb.size == width * height) { "${argb.size} pixels for $width x $height" }
    }

    val bounds get() = Box(0, 0, width, height)

    /** Each pixel's grey level, 0 to 255, in OpenCV's fixed-point weights, as the spike's conversion gave it. */
    fun gray(): IntArray = IntArray(argb.size) {
        val c = argb[it]
        ((c shr 16 and 0xFF) * 9798 + (c shr 8 and 0xFF) * 19235 + (c and 0xFF) * 3735 + (1 shl 14)) shr 15
    }

    /** The full-width band of [rows], as a raster of its own. */
    fun rows(rows: IntRange) = Raster(
        width,
        rows.last + 1 - rows.first,
        argb.copyOfRange(
            rows.first * width,
            (rows.last + 1) * width,
        ),
    )
}

/** A rectangle in a raster's pixels, right and bottom exclusive. */
data class Box(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val width get() = right - left
    val height get() = bottom - top
    val area get() = width * height

    /** Whether this is a column of vertical text: over [UPRIGHT] times as tall as wide. */
    val isUpright get() = height > UPRIGHT * width

    /** Grown by [dx] each side across and [dy] each side down, held to [within]. */
    fun grown(dx: Int, dy: Int = dx, within: Box) = Box(
        maxOf(within.left, left - dx),
        maxOf(within.top, top - dy),
        minOf(within.right, right + dx),
        minOf(within.bottom, bottom + dy),
    )

    /** The part of this box inside [bound]. */
    fun heldTo(bound: Box) = grown(0, 0, bound)

    /** Whether the two share a pixel: boxes that only touch do not. */
    fun overlaps(o: Box) = left < o.right && o.left < right && top < o.bottom && o.top < bottom

    fun holds(x: Int, y: Int) = x >= left && x < right && y >= top && y < bottom

    /** Whether this box holds the pixel at page index [p] of a page [pageWidth] wide. */
    fun holdsIndex(p: Int, pageWidth: Int): Boolean {
        val y = p / pageWidth
        return holds(p - y * pageWidth, y)
    }

    fun intersectionArea(o: Box): Int =
        maxOf(0, minOf(right, o.right) - maxOf(left, o.left)) * maxOf(0, minOf(bottom, o.bottom) - maxOf(top, o.top))

    /** The columns between the two, negative by the columns they share. */
    fun gapX(o: Box) = maxOf(left, o.left) - minOf(right, o.right)

    /** The rows between the two, negative by the rows they share. */
    fun gapY(o: Box) = maxOf(top, o.top) - minOf(bottom, o.bottom)

    /** The columns plus the rows between the two, 0 on an axis they share. */
    fun edgeGap(o: Box) = maxOf(0, gapX(o)) + maxOf(0, gapY(o))

    /** The page index, on a page [pageWidth] wide, of this box's [k]th pixel row by row. */
    fun pageIndex(k: Int, pageWidth: Int) = (top + k / width) * pageWidth + left + k % width

    /** The index of the pixel at [x], [y] in this box's own pixels, row by row. */
    fun localIndex(x: Int, y: Int) = (y - top) * width + x - left

    /** The share of this box's area that lies inside [other]. */
    fun shareIn(other: Box) = intersectionArea(other).toDouble() / maxOf(1, area)

    /** The share of the smaller box the two share. */
    fun overlap(other: Box) = maxOf(shareIn(other), other.shareIn(this))

    /** The box round this one and [other]. */
    infix fun union(other: Box) =
        Box(minOf(left, other.left), minOf(top, other.top), maxOf(right, other.right), maxOf(bottom, other.bottom))

    companion object {
        /** The box round [boxes], none of which may be missing. */
        fun around(boxes: List<Box>) = boxes.reduce(Box::union)

        /** The smallest of [boxes] holding [x], [y], the first on a tie, or null when none does. */
        fun smallestHolding(boxes: List<Box>, x: Int, y: Int) =
            boxes.filter { it.holds(x, y) }.minByOrNull { it.area }

        /**
         * One block's [lines] as they are read: columns right to left when at least half stand upright, as Japanese
         * runs, rows top to bottom otherwise. Check readings votes one recogniser's reading in this order against the
         * other's, so both take it from here.
         */
        fun inReadingOrder(lines: List<Box>): List<Box> = inReadingOrder(lines) { it }

        /** [items] in the reading order [inReadingOrder] gives the boxes [box] names. */
        fun <T> inReadingOrder(items: List<T>, box: (T) -> Box): List<T> {
            val vertical = items.count { box(it).isUpright } >= items.size / 2f
            return if (vertical) items.sortedBy { -box(it).left } else items.sortedBy { box(it).top }
        }

        private const val UPRIGHT = 1.5f
    }
}

/** One connected part of a mask: its bounding box and its pixel count. */
data class Component(val box: Box, val pixels: Int)

/** A mask's connected parts over [win] of a page [width] wide, each pixel labelled from 1, 0 for none. */
class Components(
    private val width: Int,
    private val height: Int,
    private val win: Box,
    private val labels: IntArray,
    val parts: List<Component>,
) {

    // Each part's pixels in page order, found in one pass, so a rule about one part reads only that part
    private val pixels: Array<IntArray> by lazy {
        val lists = Array(parts.size) { IntArray(parts[it].pixels) }
        val filled = IntArray(parts.size)
        for (k in labels.indices) {
            val label = labels[k]
            if (label !=
                0
            ) {
                lists[label - 1][filled[label - 1]++] = win.pageIndex(k, width)
            }
        }
        lists
    }

    /** The label at page index [p]. */
    fun label(p: Int): Int {
        val y = p / width
        val x = p - y * width
        if (!win.holds(x, y)) return 0
        return labels[win.localIndex(x, y)]
    }

    /** The page indices of [label]'s pixels in page order; none for 0 or a label past the parts. */
    fun pixelsOf(label: Int): IntArray = if (label in 1..parts.size) pixels[label - 1] else IntArray(0)

    /** [label]'s pixels as a mask on its own box. */
    fun maskOf(label: Int): Mask {
        if (label !in 1..parts.size) return Mask.empty(width, height)
        return Mask.of(width, height, parts[label - 1].box) { label(it) == label }
    }
}

/** Pixel operations over [Mask]s, each worked on the box round the mask's set pixels and its kernel's reach. */
object MaskOps {

    /** [mask] grown by a [kw] by [kh] rectangle, centred as OpenCV centres an even kernel. */
    fun dilate(mask: Mask, kw: Int, kh: Int = kw): Mask {
        val win = mask.extent()?.grown(maxOf(kw, kh), within = mask.page) ?: return mask.none()
        return Mask(mask.width, mask.height, win, dilateWhole(mask.crop(win), win.width, win.height, kw, kh))
    }

    internal fun dilateWhole(mask: BooleanArray, width: Int, height: Int, kw: Int, kh: Int): BooleanArray {
        val across = dilateRows(mask, width, height, -(kw / 2), kw - kw / 2)
        val out = BooleanArray(mask.size)
        val top = kh / 2
        for (x in 0 until width) {
            val counts = IntArray(height + 1)
            for (y in 0 until height) counts[y + 1] = counts[y] + if (across[y * width + x]) 1 else 0
            for (y in 0 until height) {
                val from = (y - top).coerceAtLeast(0)
                val to = (y - top + kh).coerceAtMost(height)
                out[y * width + x] = from < to && counts[to] - counts[from] > 0
            }
        }
        return out
    }

    /** Each pixel of [mask] set where its row holds a set one [from] until [to] columns from it. */
    internal fun dilateRows(mask: BooleanArray, width: Int, height: Int, from: Int, to: Int): BooleanArray {
        val out = BooleanArray(mask.size)
        // Prefix counts make each pixel's window a subtraction, whatever the kernel's width
        val counts = IntArray(width + 1)
        for (y in 0 until height) {
            val row = y * width
            for (x in 0 until width) counts[x + 1] = counts[x] + if (mask[row + x]) 1 else 0
            for (x in 0 until width) {
                val lo = (x + from).coerceIn(0, width)
                val hi = (x + to).coerceIn(0, width)
                out[row + x] = lo < hi && counts[hi] - counts[lo] > 0
            }
        }
        return out
    }

    /** The connected parts of [mask], joined through edges alone or through corners too ([eight]). */
    fun components(mask: Mask, eight: Boolean): Components {
        val win = mask.extent() ?: return Components(mask.width, mask.height, Box(0, 0, 0, 0), IntArray(0), emptyList())
        val (labels, parts) = componentsWhole(mask.crop(win), win.width, win.height, eight, win.left, win.top)
        return Components(
            mask.width,
            mask.height,
            win,
            labels,
            parts.map {
                val b = it.box
                Component(Box(b.left + win.left, b.top + win.top, b.right + win.left, b.bottom + win.top), it.pixels)
            },
        )
    }

    // Numbered as OpenCV numbers them, since a caller that grows a mask part by part depends on the order: 4-connected
    // parts by their first pixel row by row, 8-connected ones by their first 2x2 block, the blocks aligned to the page
    // (the window starts at [originX], [originY]) and taken row by row, as its block-based labelling scans. The order is
    // the same over any window, so a part's number does not depend on how far round it the work reached
    private fun componentsWhole(
        mask: BooleanArray,
        width: Int,
        height: Int,
        eight: Boolean,
        originX: Int,
        originY: Int,
    ): Pair<IntArray, List<Component>> {
        val labels = IntArray(mask.size)
        val parts = mutableListOf<Component>()
        val stack = IntArray(mask.size)
        fun fill(start: Int) {
            if (!mask[start] || labels[start] != 0) return
            val label = parts.size + 1
            var size = 0
            var count = 0
            var left = width
            var top = height
            var right = -1
            var bottom = -1
            stack[size++] = start
            labels[start] = label
            while (size > 0) {
                val at = stack[--size]
                val x = at % width
                val y = at / width
                count++
                if (x < left) left = x
                if (x > right) right = x
                if (y < top) top = y
                if (y > bottom) bottom = y
                for (dy in -1..1) {
                    for (dx in -1..1) {
                        if ((dx == 0 && dy == 0) || (!eight && dx != 0 && dy != 0)) continue
                        val nx = x + dx
                        val ny = y + dy
                        if (nx < 0 || ny < 0 || nx >= width || ny >= height) continue
                        val next = ny * width + nx
                        if (mask[next] && labels[next] == 0) {
                            labels[next] = label
                            stack[size++] = next
                        }
                    }
                }
            }
            parts += Component(Box(left, top, right + 1, bottom + 1), count)
        }
        if (!eight) {
            for (start in mask.indices) fill(start)
        } else {
            // A block starts on an even page row and column, so the window's first one may hang off its edge
            var y0 = -(originY and 1)
            while (y0 < height) {
                var x0 = -(originX and 1)
                while (x0 < width) {
                    for (y in maxOf(0, y0)..minOf(height - 1, y0 + 1)) {
                        for (x in maxOf(0, x0)..minOf(width - 1, x0 + 1)) fill(y * width + x)
                    }
                    x0 += 2
                }
                y0 += 2
            }
        }
        return labels to parts
    }

    /**
     * For each pixel, the label of the nearest labelled pixel in [labels] (0 is unlabelled) and the distance to it,
     * by a two-pass chamfer (3 across, 4 diagonally, then divided by 3), close to the Euclidean distance OpenCV gives.
     */
    fun nearestLabel(labels: IntArray, width: Int, height: Int): Pair<IntArray, FloatArray> {
        val far = Int.MAX_VALUE / 2
        val dist = IntArray(labels.size) { if (labels[it] != 0) 0 else far }
        val near = labels.copyOf()
        fun relax(at: Int, from: Int, step: Int) {
            if (dist[from] + step < dist[at]) {
                dist[at] = dist[from] + step
                near[at] = near[from]
            }
        }
        for (y in 0 until height) {
            for (x in 0 until width) {
                val at = y * width + x
                if (x > 0) relax(at, at - 1, 3)
                if (y > 0) {
                    relax(at, at - width, 3)
                    if (x > 0) relax(at, at - width - 1, 4)
                    if (x < width - 1) relax(at, at - width + 1, 4)
                }
            }
        }
        for (y in height - 1 downTo 0) {
            for (x in width - 1 downTo 0) {
                val at = y * width + x
                if (x < width - 1) relax(at, at + 1, 3)
                if (y < height - 1) {
                    relax(at, at + width, 3)
                    if (x < width - 1) relax(at, at + width + 1, 4)
                    if (x > 0) relax(at, at + width - 1, 4)
                }
            }
        }
        return near to FloatArray(dist.size) { if (dist[it] >= far) Float.MAX_VALUE else dist[it] / 3f }
    }

    /** [mask] scaled to [toWidth] by [toHeight] by nearest pixel, as OpenCV's INTER_NEAREST picks it. */
    fun resizeNearest(mask: BooleanArray, width: Int, height: Int, toWidth: Int, toHeight: Int): BooleanArray {
        // Through the inverse of the scale in doubles, as OpenCV steps: an exact integer ratio picks another pixel
        val stepX = 1.0 / (toWidth.toDouble() / width)
        val stepY = 1.0 / (toHeight.toDouble() / height)
        return BooleanArray(toWidth * toHeight) {
            val x = minOf(floor((it % toWidth) * stepX).toInt(), width - 1)
            val y = minOf(floor((it / toWidth) * stepY).toInt(), height - 1)
            mask[y * width + x]
        }
    }
}
