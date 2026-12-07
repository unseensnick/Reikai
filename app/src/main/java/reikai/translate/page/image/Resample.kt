package reikai.translate.page.image

import kotlin.math.abs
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
