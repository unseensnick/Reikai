package reikai.translate.page.image

import kotlin.math.floor

/** A page's pixels as 0xAARRGGBB, row by row, kept apart from Android's bitmap so the page rules run on the JVM. */
class Raster(val width: Int, val height: Int, val argb: IntArray) {
    init {
        require(argb.size == width * height) { "${argb.size} pixels for $width x $height" }
    }

    /** Each pixel's grey level, 0 to 255, in OpenCV's fixed-point weights, as the spike's conversion gave it. */
    fun gray(): IntArray = IntArray(argb.size) {
        val c = argb[it]
        ((c shr 16 and 0xFF) * 9798 + (c shr 8 and 0xFF) * 19235 + (c and 0xFF) * 3735 + (1 shl 14)) shr 15
    }
}

/** A rectangle in a raster's pixels, right and bottom exclusive. */
data class Box(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val width get() = right - left
    val height get() = bottom - top
    val area get() = width * height
}

/** One connected part of a mask: its bounding box and its pixel count. */
data class Component(val box: Box, val pixels: Int)

/** A mask's connected parts, each pixel labelled with its part's number from 1, 0 for none. */
class Components(val labels: IntArray, val parts: List<Component>) {

    // Each part's pixels in page order, found in one pass, so a rule about one part reads only that part
    private val pixels: Array<IntArray> by lazy {
        val lists = Array(parts.size) { IntArray(parts[it].pixels) }
        val filled = IntArray(parts.size)
        for (p in labels.indices) {
            val label = labels[p]
            if (label != 0) lists[label - 1][filled[label - 1]++] = p
        }
        lists
    }

    /** The page indices of [label]'s pixels in page order; none for 0 or a label past the parts. */
    fun pixelsOf(label: Int): IntArray = if (label in 1..parts.size) pixels[label - 1] else IntArray(0)

    /** [label]'s pixels as a mask over the whole page. */
    fun maskOf(label: Int): BooleanArray = BooleanArray(labels.size).also { mask ->
        pixelsOf(label).forEach {
            mask[it] =
                true
        }
    }
}

/** Pixel operations over masks as `BooleanArray`s of a raster's size, row by row. */
object MaskOps {

    /** [mask] grown by a [kw] by [kh] rectangle, centred as OpenCV centres an even kernel. */
    fun dilate(mask: BooleanArray, width: Int, height: Int, kw: Int, kh: Int = kw): BooleanArray {
        val local = Local.of(mask, width, height, maxOf(kw, kh)) ?: return BooleanArray(mask.size)
        return local.paste(dilateWhole(local.crop(mask), local.win.width, local.win.height, kw, kh))
    }

    private fun dilateWhole(mask: BooleanArray, width: Int, height: Int, kw: Int, kh: Int): BooleanArray {
        val across = BooleanArray(mask.size)
        val left = kw / 2
        for (y in 0 until height) {
            val row = y * width
            // Prefix counts make each pixel's window a subtraction, whatever the kernel's width
            val counts = IntArray(width + 1)
            for (x in 0 until width) counts[x + 1] = counts[x] + if (mask[row + x]) 1 else 0
            for (x in 0 until width) {
                val from = (x - left).coerceAtLeast(0)
                val to = (x - left + kw).coerceAtMost(width)
                across[row + x] = from < to && counts[to] - counts[from] > 0
            }
        }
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

    /** The connected parts of [mask], joined through edges alone or through corners too ([eight]). */
    fun components(mask: BooleanArray, width: Int, height: Int, eight: Boolean): Components {
        val local = Local.of(mask, width, height, 0) ?: return Components(IntArray(mask.size), emptyList())
        val win = local.win
        val found = componentsWhole(local.crop(mask), win.width, win.height, eight, win.left, win.top)
        return Components(
            local.paste(found.labels),
            found.parts.map {
                val b = it.box
                Component(Box(b.left + win.left, b.top + win.top, b.right + win.left, b.bottom + win.top), it.pixels)
            },
        )
    }

    // Numbered as OpenCV numbers them, since a caller that grows a mask part by part depends on the order: 4-connected
    // parts by their first pixel row by row, 8-connected ones by their first 2x2 block, the blocks aligned to the page
    // (the window starts at [originX], [originY]) and taken row by row, as its block-based labelling scans
    private fun componentsWhole(
        mask: BooleanArray,
        width: Int,
        height: Int,
        eight: Boolean,
        originX: Int,
        originY: Int,
    ): Components {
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
        return Components(labels, parts)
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
