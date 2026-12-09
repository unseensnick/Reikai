package reikai.translate.page.image

import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * The shape operations the page erase took from OpenCV, ported to give OpenCV's answers: its integer chamfer distance
 * map, its elliptical structuring element, holes filled as its outer contours fill them, and its replicated-border
 * median blur. Masks are `BooleanArray`s of a raster's size, row by row.
 */
object ShapeOps {

    /**
     * Each set pixel's distance to the nearest unset one, as OpenCV's `distanceTransform` with `DIST_L2` measures it
     * over a [maskSize] of 3 or 5: chamfer weights in 1/65536 steps. That is OpenCV's own code; pip's OpenCV answers
     * through IPP unless told not to, which sums floats and breaks ties apart, so the fixtures turn IPP off.
     */
    fun distance(mask: BooleanArray, width: Int, height: Int, maskSize: Int): FloatArray {
        require(maskSize == 3 || maskSize == 5) { "mask size $maskSize" }
        // One unset pixel round the set ones: no path to a further one is shorter than through it
        val local = Local.of(mask, width, height, 1) ?: return FloatArray(mask.size)
        return local.paste(distanceWhole(local.crop(mask), local.win.width, local.win.height, maskSize))
    }

    private fun distanceWhole(mask: BooleanArray, width: Int, height: Int, maskSize: Int): FloatArray {
        val border = maskSize / 2
        val (a, b, c) = if (maskSize ==
            3
        ) {
            Triple(fix(0.955), fix(1.3693), 0)
        } else {
            Triple(fix(1.0), fix(1.4), fix(2.1969))
        }
        val step = width + 2 * border
        val tmp = IntArray(step * (height + 2 * border)) { FAR }
        fun at(y: Int, x: Int) = (y + border) * step + x + border
        for (y in 0 until height) {
            for (x in 0 until width) {
                val i = at(y, x)
                if (!mask[y * width + x]) {
                    tmp[i] = 0
                    continue
                }
                var d = minOf(tmp[i - step - 1] + b, tmp[i - step] + a, tmp[i - step + 1] + b, tmp[i - 1] + a)
                if (maskSize == 5) {
                    d = minOf(d, tmp[i - 2 * step - 1] + c, tmp[i - 2 * step + 1] + c)
                    d = minOf(d, tmp[i - step - 2] + c, tmp[i - step + 2] + c)
                }
                tmp[i] = d
            }
        }
        val out = FloatArray(width * height)
        for (y in height - 1 downTo 0) {
            for (x in width - 1 downTo 0) {
                val i = at(y, x)
                var d = tmp[i]
                if (d > a) {
                    d = minOf(d, tmp[i + step + 1] + b, tmp[i + step] + a, tmp[i + step - 1] + b, tmp[i + 1] + a)
                    if (maskSize == 5) {
                        d = minOf(d, tmp[i + 2 * step + 1] + c, tmp[i + 2 * step - 1] + c)
                        d = minOf(d, tmp[i + step + 2] + c, tmp[i + step - 2] + c)
                    }
                    tmp[i] = d
                }
                out[y * width + x] = d * SCALE
            }
        }
        return out
    }

    /** [mask] shrunk by a [k] square, the page's edge counting as set, as OpenCV's `erode` takes it. */
    fun erode(mask: BooleanArray, width: Int, height: Int, k: Int): BooleanArray {
        val local = Local.of(mask, width, height, k) ?: return BooleanArray(mask.size)
        return local.paste(
            complement(MaskOps.dilate(complement(local.crop(mask)), local.win.width, local.win.height, k)),
        )
    }

    /**
     * [mask] grown by OpenCV's [k] by [k] `MORPH_ELLIPSE`, worked only round its set pixels: nothing reaches further
     * than half the kernel from them.
     */
    fun dilateEllipse(mask: BooleanArray, width: Int, height: Int, k: Int): BooleanArray {
        val local = Local.of(mask, width, height, k / 2) ?: return BooleanArray(mask.size)
        return local.paste(dilateWhole(local.crop(mask), local.win.width, local.win.height, k))
    }

    /**
     * [mask] closed by OpenCV's [k] ellipse: grown, then shrunk with the page's edge counting as set. Worked round its
     * set pixels, two half kernels out, so the shrink never reaches a cut edge that is not the page's.
     */
    fun closeEllipse(mask: BooleanArray, width: Int, height: Int, k: Int): BooleanArray {
        val local = Local.of(mask, width, height, 2 * (k / 2)) ?: return BooleanArray(mask.size)
        val w = local.win.width
        val h = local.win.height
        return local.paste(complement(dilateWhole(complement(dilateWhole(local.crop(mask), w, h, k)), w, h, k)))
    }

    /** One horizontal run per row of the ellipse, over the whole of [mask]. */
    private fun dilateWhole(mask: BooleanArray, width: Int, height: Int, k: Int): BooleanArray {
        val out = BooleanArray(mask.size)
        val r = k / 2
        val runs = HashMap<Pair<Int, Int>, BooleanArray>()
        for (i in 0 until k) {
            val dy = i - r
            val dx = (r * sqrt((r * r - dy * dy).toDouble() / (r * r))).roundToInt()
            val from = maxOf(r - dx, 0) - r
            val to = minOf(r + dx + 1, k) - r
            // The row's window, columns from..to-1 relative to the pixel; rows of equal width share one pass
            val across = runs.getOrPut(from to to) { window(mask, width, height, from, to) }
            for (y in 0 until height) {
                val sy = y + dy
                if (sy < 0 || sy >= height) continue
                for (x in 0 until width) if (across[sy * width + x]) out[y * width + x] = true
            }
        }
        return out
    }

    /** [mask] with every hole filled: what no 4-connected path of unset pixels joins to the page's edge. */
    fun fillHoles(mask: BooleanArray, width: Int, height: Int): BooleanArray {
        // One unset pixel round the set ones: everything past it is joined to the page's edge already
        val local = Local.of(mask, width, height, 1) ?: return BooleanArray(mask.size)
        return local.paste(fillWhole(local.crop(mask), local.win.width, local.win.height))
    }

    private fun fillWhole(mask: BooleanArray, width: Int, height: Int): BooleanArray {
        val outside = BooleanArray(mask.size)
        val stack = IntArray(mask.size)
        var size = 0
        fun push(at: Int) {
            if (!mask[at] && !outside[at]) {
                outside[at] = true
                stack[size++] = at
            }
        }
        for (x in 0 until width) {
            push(x)
            push((height - 1) * width + x)
        }
        for (y in 0 until height) {
            push(y * width)
            push(y * width + width - 1)
        }
        while (size > 0) {
            val at = stack[--size]
            val x = at % width
            if (x > 0) push(at - 1)
            if (x < width - 1) push(at + 1)
            if (at >= width) push(at - width)
            if (at < mask.size - width) push(at + width)
        }
        return BooleanArray(mask.size) { !outside[it] }
    }

    /** [gray] (0 to 255) median-filtered over a [k] square, the edge pixels repeated outward, as OpenCV's `medianBlur`. */
    fun median(gray: IntArray, width: Int, height: Int, k: Int): IntArray {
        val r = k / 2
        val rank = k * k / 2
        val out = IntArray(gray.size)
        val histogram = IntArray(BINS)
        fun pixel(x: Int, y: Int) = gray[y.coerceIn(0, height - 1) * width + x.coerceIn(0, width - 1)]
        for (y in 0 until height) {
            histogram.fill(0)
            for (dy in -r..r) for (dx in -r..r) histogram[pixel(dx, y + dy)]++
            for (x in 0 until width) {
                if (x > 0) {
                    for (dy in -r..r) {
                        histogram[pixel(x - r - 1, y + dy)]--
                        histogram[pixel(x + r, y + dy)]++
                    }
                }
                var seen = 0
                var value = 0
                while (true) {
                    seen += histogram[value]
                    if (seen > rank) break
                    value++
                }
                out[y * width + x] = value
            }
        }
        return out
    }

    /** The [p]th percentile of [values], interpolated between the two nearest as NumPy's default does. */
    fun percentile(
        values: IntArray,
        p: Double,
    ): Double = percentile(DoubleArray(values.size) { values[it].toDouble() }, p)

    /** As the whole-number [percentile], over real values. */
    fun percentile(values: DoubleArray, p: Double): Double {
        require(values.isNotEmpty()) { "no values" }
        val sorted = values.sorted()
        val at = p / 100 * (sorted.size - 1)
        val low = floor(at).toInt()
        val high = minOf(low + 1, sorted.size - 1)
        return sorted[low] + (at - low) * (sorted[high] - sorted[low])
    }

    private fun window(mask: BooleanArray, width: Int, height: Int, from: Int, to: Int): BooleanArray {
        val out = BooleanArray(mask.size)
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

    private fun complement(mask: BooleanArray) = BooleanArray(mask.size) { !mask[it] }

    private fun fix(metric: Double) = (metric * (1 shl SHIFT)).roundToInt()

    private const val SHIFT = 16
    private const val SCALE = 1f / (1 shl SHIFT)
    private const val FAR = Int.MAX_VALUE shr 2
    private const val BINS = 256
}
