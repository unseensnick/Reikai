package reikai.translate.page.image

import kotlin.math.exp

/**
 * OpenCV's `GaussianBlur` of a float plane with the kernel size left to [sigma], the page's edge reflected without
 * repeating its last pixel (`BORDER_REFLECT_101`). Its sums run in single precision as OpenCV's do, though not always in
 * OpenCV's order, so a value can differ from it in the last few bits.
 */
object Smooth {

    /** [plane] blurred, computed for [region] only: the region's values, row by row. */
    fun gaussian(plane: FloatArray, width: Int, height: Int, sigma: Double, region: Box): FloatArray {
        val kernel = kernel(sigma)
        val r = kernel.size / 2
        val rw = region.width
        // Each source row the region's column pass reads, filtered across: rows top - r until bottom + r
        val across = FloatArray((region.height + 2 * r) * rw)
        for (i in 0 until region.height + 2 * r) {
            val row = reflect(region.top - r + i, height) * width
            // A row with nothing in reach sums to exactly zero, as the across array already holds
            if (!anyInReach(plane, row, region, r, width)) continue
            for (x in 0 until rw) {
                var s = 0f
                for (j in kernel.indices) s += kernel[j] * plane[row + reflect(region.left + x - r + j, width)]
                across[i * rw + x] = s
            }
        }
        val out = FloatArray(region.height * rw)
        for (y in 0 until region.height) {
            for (x in 0 until rw) {
                val at = (y + r) * rw + x
                var s = kernel[r] * across[at]
                for (k in 1..r) s += kernel[r + k] * (across[at + k * rw] + across[at - k * rw])
                out[y * rw + x] = s
            }
        }
        return out
    }

    private fun anyInReach(plane: FloatArray, row: Int, region: Box, r: Int, width: Int): Boolean {
        if (region.left - r < 0 || region.right + r > width) return (0 until width).any { plane[row + it] != 0f }
        return (region.left - r until region.right + r).any { plane[row + it] != 0f }
    }

    /** OpenCV's kernel for a float image: size from [sigma] (four of it each way), weights summed in doubles. */
    private fun kernel(sigma: Double): FloatArray {
        val n = Math.rint(sigma * 4 * 2 + 1).toInt() or 1
        val scale = -0.125 / (sigma * sigma)
        val half = (n - 1) / 2
        val values = DoubleArray(half) { i -> (1 - n + 2 * i).toDouble().let { x -> exp(x * x * scale) } }
        val sum = values.sum() * 2 + 1
        val mul = 1 / sum
        return FloatArray(n) { i ->
            when {
                i < half -> (values[i] * mul).toFloat()
                i > half -> (values[n - 1 - i] * mul).toFloat()
                else -> mul.toFloat()
            }
        }
    }

    private fun reflect(at: Int, size: Int): Int {
        if (size == 1) return 0
        var p = at
        while (p < 0 || p >= size) p = if (p < 0) -p else 2 * size - 2 - p
        return p
    }
}
