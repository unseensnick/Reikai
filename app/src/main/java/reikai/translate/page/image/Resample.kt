package reikai.translate.page.image

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * A plane of 0 to 255 values scaled by bilinear weights, rounded back to whole values after each direction, as the
 * models' own preprocessing did. With [antialias] a shrink widens the filter to the scale, as Pillow's BILINEAR does
 * (manga-ocr's processor); without it each output pixel blends its two nearest, as OpenCV's INTER_LINEAR does (the
 * text detector's).
 */
fun resample(plane: IntArray, width: Int, height: Int, toWidth: Int, toHeight: Int, antialias: Boolean): IntArray {
    val across = Taps.of(width, toWidth, antialias)
    val rows = IntArray(toWidth * height)
    for (y in 0 until height) {
        for (x in 0 until toWidth) rows[y * toWidth + x] = across.apply(x) { plane[y * width + it] }
    }
    val down = Taps.of(height, toHeight, antialias)
    val out = IntArray(toWidth * toHeight)
    for (y in 0 until toHeight) {
        for (x in 0 until toWidth) out[y * toWidth + x] = down.apply(y) { rows[it * toWidth + x] }
    }
    return out
}

/** A plane of real values scaled by OpenCV's INTER_LINEAR weights, unrounded: a mask model's logits brought to the page. */
fun resample(plane: FloatArray, width: Int, height: Int, toWidth: Int, toHeight: Int): FloatArray {
    val across = Taps.of(width, toWidth, antialias = false)
    val rows = FloatArray(toWidth * height)
    for (y in 0 until height) {
        for (x in 0 until toWidth) rows[y * toWidth + x] = across.sum(x) { plane[y * width + it].toDouble() }.toFloat()
    }
    val down = Taps.of(height, toHeight, antialias = false)
    val out = FloatArray(toWidth * toHeight)
    for (y in 0 until toHeight) {
        for (x in 0 until toWidth) out[y * toWidth + x] = down.sum(y) { rows[it * toWidth + x].toDouble() }.toFloat()
    }
    return out
}

/** Each output position's first input index and its normalised weights. */
private class Taps(val first: IntArray, val weights: Array<DoubleArray>) {

    inline fun apply(at: Int, value: (Int) -> Int): Int = sum(at) { value(it).toDouble() }.roundToInt().coerceIn(0, 255)

    inline fun sum(at: Int, value: (Int) -> Double): Double {
        var sum = 0.0
        val w = weights[at]
        for (k in w.indices) sum += w[k] * value(first[at] + k)
        return sum
    }

    companion object {
        fun of(from: Int, to: Int, antialias: Boolean): Taps {
            val scale = from.toDouble() / to
            val spread = if (antialias) max(scale, 1.0) else 1.0
            val first = IntArray(to)
            val weights = Array(to) { i ->
                val center = (i + 0.5) * scale
                val lo = (center - spread + 0.5).toInt().coerceAtLeast(0)
                val hi = (center + spread + 0.5).toInt().coerceAtMost(from)
                first[i] = lo
                val w = DoubleArray(hi - lo) { k -> (1.0 - abs((lo + k - center + 0.5) / spread)).coerceAtLeast(0.0) }
                val total = w.sum()
                if (total > 0.0) for (k in w.indices) w[k] /= total
                w
            }
            return Taps(first, weights)
        }
    }
}

/**
 * A plane of 0 to 255 values scaled as OpenCV's INTER_AREA scales it: a shrink makes each output pixel the mean of the
 * input it covers, partly covered pixels weighted by their share, in its float steps; where either side grows (a patch
 * clipped by a small page) it blends the two nearest in fixed point, as OpenCV falls back to.
 */
fun resizeArea(plane: IntArray, width: Int, height: Int, toWidth: Int, toHeight: Int): IntArray {
    val scaleX = 1.0 / (toWidth.toDouble() / width)
    val scaleY = 1.0 / (toHeight.toDouble() / height)
    if (scaleX < 1 || scaleY < 1) return areaGrow(plane, width, height, toWidth, toHeight)
    val stepX = Math.rint(scaleX).toInt()
    val stepY = Math.rint(scaleY).toInt()
    val out = IntArray(toWidth * toHeight)
    if (abs(scaleX - stepX) < EPSILON && abs(scaleY - stepY) < EPSILON) {
        // A whole-number shrink: a plain block mean, which OpenCV rounds by integers for a halving
        val area = stepX * stepY
        for (y in 0 until toHeight) {
            for (x in 0 until toWidth) {
                var sum = 0
                for (dy in 0 until stepY) {
                    for (dx in 0 until stepX) {
                        sum +=
                            plane[(y * stepY + dy) * width + x * stepX + dx]
                    }
                }
                out[y * toWidth + x] = if (stepX == 2 && stepY == 2) (sum + 2) shr 2 else roundByte(sum * (1f / area))
            }
        }
        return out
    }
    val across = areaTaps(width, toWidth, scaleX)
    val down = areaTaps(height, toHeight, scaleY)
    val row = FloatArray(toWidth)
    val sum = FloatArray(toWidth)
    var j = 0
    for (y in 0 until toHeight) {
        sum.fill(0f)
        while (j < down.size && down[j].to == y) {
            row.fill(0f)
            val from = down[j].from * width
            for (t in across) row[t.to] += plane[from + t.from] * t.alpha
            for (x in 0 until toWidth) sum[x] += down[j].alpha * row[x]
            j++
        }
        for (x in 0 until toWidth) out[y * toWidth + x] = roundByte(sum[x])
    }
    return out
}

/**
 * A three-channel image's [planes] scaled by OpenCV's INTER_CUBIC, edge pixels repeated outward: fixed point across,
 * then down in floats over blocks of eight interleaved values, the few left at a row's end in fixed point.
 */
fun resizeCubic(planes: Array<IntArray>, width: Int, height: Int, toWidth: Int, toHeight: Int): Array<IntArray> {
    val (xFrom, xWeights) = cubicTaps(width, toWidth)
    val (yFrom, yWeights) = cubicTaps(height, toHeight)
    val vectored = toWidth * planes.size / 8 * 8
    return Array(planes.size) { c ->
        val plane = planes[c]
        val rows = IntArray(toWidth * height)
        for (y in 0 until height) {
            for (x in 0 until toWidth) {
                var v = 0
                for (k in 0 until 4) {
                    v +=
                        plane[y * width + (xFrom[x] - 1 + k).coerceIn(0, width - 1)] * xWeights[x * 4 + k]
                }
                rows[y * toWidth + x] = v
            }
        }
        val out = IntArray(toWidth * toHeight)
        for (y in 0 until toHeight) {
            val b = IntArray(4) { yWeights[y * 4 + it] }
            val f = FloatArray(4) { b[it] * CUBIC_UNSCALE }
            for (x in 0 until toWidth) {
                val s = IntArray(4) { rows[(yFrom[y] - 1 + it).coerceIn(0, height - 1) * toWidth + x] }
                out[y * toWidth + x] = if (x * planes.size + c < vectored) {
                    Math.rint(
                        (s[0] * f[0] + (s[1] * f[1] + (s[2] * f[2] + s[3] * f[3]))).toDouble(),
                    ).toInt().coerceIn(0, 255)
                } else {
                    ((s[0] * b[0] + s[1] * b[1] + s[2] * b[2] + s[3] * b[3] + (1 shl CUBIC_SHIFT - 1)) shr CUBIC_SHIFT)
                        .coerceIn(0, 255)
                }
            }
        }
        out
    }
}

/** OpenCV's INTER_AREA where a side grows: linear in 1/2048 steps, each step placed by the area of the cell it ends. */
private fun areaGrow(plane: IntArray, width: Int, height: Int, toWidth: Int, toHeight: Int): IntArray {
    val (xFrom, xWeights) = linearAreaTaps(width, toWidth)
    val (yFrom, yWeights) = linearAreaTaps(height, toHeight)
    val rows = IntArray(toWidth * height)
    for (y in 0 until height) {
        for (x in 0 until toWidth) {
            val s = xFrom[x]
            rows[y * toWidth + x] = if (s >= width - 1) {
                plane[y * width + width - 1] * LINEAR_ONE
            } else {
                plane[y * width + s] * xWeights[x * 2] + plane[y * width + s + 1] * xWeights[x * 2 + 1]
            }
        }
    }
    val out = IntArray(toWidth * toHeight)
    for (y in 0 until toHeight) {
        val r0 = yFrom[y].coerceIn(0, height - 1) * toWidth
        val r1 = (yFrom[y] + 1).coerceIn(0, height - 1) * toWidth
        val b0 = yWeights[y * 2]
        val b1 = yWeights[y * 2 + 1]
        for (x in 0 until toWidth) {
            out[y * toWidth + x] =
                ((((b0 * (rows[r0 + x] shr 4)) shr 16) + ((b1 * (rows[r1 + x] shr 4)) shr 16) + 2) shr 2)
                    .coerceIn(0, 255)
        }
    }
    return out
}

/** Each output position's first input index and its two weights in 1/2048 steps, as OpenCV places INTER_AREA's. */
private fun linearAreaTaps(from: Int, to: Int): Pair<IntArray, IntArray> {
    val inverse = to.toDouble() / from
    val scale = 1.0 / inverse
    val first = IntArray(to)
    val weights = IntArray(to * 2)
    for (d in 0 until to) {
        var s = floor(d * scale).toInt()
        var f = ((d + 1) - (s + 1) * inverse).toFloat()
        f = if (f <= 0) 0f else f - floor(f)
        if (s >= from - 1) {
            f = 0f
            s = from - 1
        }
        first[d] = s
        weights[d * 2] = Math.rint(((1f - f) * LINEAR_ONE).toDouble()).toInt()
        weights[d * 2 + 1] = Math.rint((f * LINEAR_ONE).toDouble()).toInt()
    }
    return first to weights
}

private class AreaTap(val to: Int, val from: Int, val alpha: Float)

private fun areaTaps(from: Int, to: Int, scale: Double): List<AreaTap> = buildList {
    for (d in 0 until to) {
        val start = d * scale
        val end = start + scale
        val cell = minOf(scale, from - start)
        var first = ceil(start).toInt()
        val last = minOf(floor(end).toInt(), from - 1)
        first = minOf(first, last)
        if (first - start > 1e-3) add(AreaTap(d, first - 1, ((first - start) / cell).toFloat()))
        for (s in first until last) add(AreaTap(d, s, (1.0 / cell).toFloat()))
        if (end - last > 1e-3) add(AreaTap(d, last, (minOf(minOf(end - last, 1.0), cell) / cell).toFloat()))
    }
}

/** Each output position's input index (the second of its four taps) and the four weights in 1/2048 steps. */
private fun cubicTaps(from: Int, to: Int): Pair<IntArray, IntArray> {
    val scale = 1.0 / (to.toDouble() / from)
    val first = IntArray(to)
    val weights = IntArray(to * 4)
    for (d in 0 until to) {
        var f = ((d + 0.5) * scale - 0.5).toFloat()
        val s = floor(f).toInt()
        f -= s
        first[d] = s
        val c0 = ((CUBIC_A * (f + 1) - 5 * CUBIC_A) * (f + 1) + 8 * CUBIC_A) * (f + 1) - 4 * CUBIC_A
        val c1 = ((CUBIC_A + 2) * f - (CUBIC_A + 3)) * f * f + 1
        val c2 = ((CUBIC_A + 2) * (1 - f) - (CUBIC_A + 3)) * (1 - f) * (1 - f) + 1
        val c3 = 1f - c0 - c1 - c2
        floatArrayOf(c0, c1, c2, c3).forEachIndexed { k, c ->
            weights[d * 4 + k] =
                Math.rint((c * CUBIC_ONE).toDouble()).toInt()
        }
    }
    return first to weights
}

private fun roundByte(v: Float): Int = Math.rint(v.toDouble()).toInt().coerceIn(0, 255)

private const val EPSILON = 2.220446049250313e-16
private const val CUBIC_A = -0.75f
private const val CUBIC_ONE = 2048f
private const val CUBIC_SHIFT = 22
private const val LINEAR_ONE = 2048
private const val CUBIC_UNSCALE = 1f / (CUBIC_ONE * CUBIC_ONE)
