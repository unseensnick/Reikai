package reikai.translate.page.image

import java.util.PriorityQueue
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * OpenCV's classic inpainting (`inpaint` with `INPAINT_TELEA`) on a colour page: the hole is filled from its edge
 * inward in order of distance, each pixel a weighted blend of the known pixels within [Inpaint.telea]'s radius,
 * steered along the edge's direction. Ported step for step, single precision where OpenCV is, including its quirks
 * (an image gradient doubled where it means to be halved), so its answers match.
 */
object Inpaint {

    /** Fills [hole] in the three 0 to 255 [planes] in place. */
    fun telea(planes: Array<IntArray>, hole: BooleanArray, width: Int, height: Int, radius: Int = 3) {
        val range = radius.coerceIn(1, 100)
        val cols = width + 2
        val rows = height + 2

        // Padded by one pixel all round, as OpenCV's working grids are
        fun at(i: Int, j: Int) = i * cols + j
        val inside = BooleanArray(rows * cols)
        for (y in 0 until height) for (x in 0 until width) if (hole[y * width + x]) inside[at(y + 1, x + 1)] = true
        clearBorder(inside, rows, cols)
        val band = BooleanArray(rows * cols)
        for (i in 1 until rows - 1) {
            for (j in 1 until cols - 1) {
                val k = at(i, j)
                band[k] = !inside[k] && (inside[k - 1] || inside[k + 1] || inside[k - cols] || inside[k + cols])
            }
        }
        val t = FloatArray(rows * cols) { 1.0e6f }
        val f = ByteArray(rows * cols)
        for (k in f.indices) {
            if (band[k]) {
                f[k] = BAND
                t[k] = 0f
            }
            if (inside[k]) f[k] = INSIDE
        }

        // The distance outward from the hole's edge, negated, so the blend weighs known pixels by their level too
        val near = MaskOps.dilate(Mask.page(cols, rows, inside), 2 * range + 1).toPage()
        val outer = ByteArray(rows * cols) { if (near[it] && !inside[it] && !band[it]) INSIDE else KNOWN }
        clearBorder(outer, rows, cols)
        march(outer, t, queueOf(band, cols), rows, cols, negate = true)

        val heap = queueOf(band, cols)
        while (true) {
            val e = heap.poll() ?: break
            f[at(e.i, e.j)] = KNOWN
            for (q in 0 until 4) {
                val i = e.i + DI[q]
                val j = e.j + DJ[q]
                if (i <= 0 || j <= 0 || i > rows - 1 || j > cols - 1) continue
                if (f[at(i, j)] != INSIDE) continue
                val dist = solveAround(i, j, f, t, cols)
                t[at(i, j)] = dist
                val gradTx = gradient(f, t, at(i, j), 1)
                val gradTy = gradient(f, t, at(i, j), cols)
                for (c in 0 until 3) fillPixel(planes[c], f, t, i, j, range, rows, cols, width, gradTx, gradTy)
                f[at(i, j)] = BAND
                heap.push(i, j, dist)
            }
        }
    }

    private fun fillPixel(
        out: IntArray,
        f: ByteArray,
        t: FloatArray,
        i: Int,
        j: Int,
        range: Int,
        rows: Int,
        cols: Int,
        width: Int,
        gradTx: Float,
        gradTy: Float,
    ) {
        fun px(y: Int, x: Int) = out[y * width + x]
        fun known(k: Int, l: Int) = f[k * cols + l] != INSIDE
        var ia = 0f
        var jx = 0f
        var jy = 0f
        var s = 1.0e-20f
        val tij = t[i * cols + j]
        for (k in i - range..i + range) {
            val km = k - 1 + (if (k == 1) 1 else 0)
            val kp = k - 1 - (if (k == rows - 2) 1 else 0)
            for (l in j - range..j + range) {
                val lm = l - 1 + (if (l == 1) 1 else 0)
                val lp = l - 1 - (if (l == cols - 2) 1 else 0)
                if (k <= 0 || l <= 0 || k >= rows - 1 || l >= cols - 1) continue
                if (!known(k, l) || (l - j) * (l - j) + (k - i) * (k - i) > range * range) continue
                val ry = (i - k).toFloat()
                val rx = (j - l).toFloat()
                val len = rx * rx + ry * ry
                val dst = (1.0 / (len * sqrt(len.toDouble()))).toFloat()
                val lev = (1.0 / (1 + abs(t[k * cols + l] - tij))).toFloat()
                var dir = rx * gradTx + ry * gradTy
                if (abs(dir) <= 0.01) dir = 0.000001f
                val w = abs(dst * lev * dir)
                val gradIx = when {
                    known(k, l + 1) && known(k, l - 1) -> (px(km, lp + 1) - px(km, lm - 1)).toFloat() * 2.0f
                    known(k, l + 1) -> (px(km, lp + 1) - px(km, lm)).toFloat()
                    known(k, l - 1) -> (px(km, lp) - px(km, lm - 1)).toFloat()
                    else -> 0f
                }
                val gradIy = when {
                    known(k + 1, l) && known(k - 1, l) -> (px(kp + 1, lm) - px(km - 1, lm)).toFloat() * 2.0f
                    known(k + 1, l) -> (px(kp + 1, lm) - px(km, lm)).toFloat()
                    known(k - 1, l) -> (px(kp, lm) - px(km - 1, lm)).toFloat()
                    else -> 0f
                }
                ia += w * px(k - 1, l - 1).toFloat()
                jx -= w * (gradIx * rx)
                jy -= w * (gradIy * ry)
                s += w
            }
        }
        val sat = ia / s + (jx + jy) / (sqrt((jx * jx + jy * jy).toDouble()).toFloat() + 1.0e-20f)
        out[(i - 1) * width + j - 1] = Math.rint(sat + 0.5).toInt().coerceIn(0, 255)
    }

    /** The arrival time's slope across [k] along [step] (1 across, a row down), from whichever sides are known. */
    private fun gradient(f: ByteArray, t: FloatArray, k: Int, step: Int): Float {
        val after = f[k + step] != INSIDE
        val before = f[k - step] != INSIDE
        return when {
            after && before -> (t[k + step] - t[k - step]) * 0.5f
            after -> t[k + step] - t[k]
            before -> t[k] - t[k - step]
            else -> 0f
        }
    }

    /** The fast marching that times the band outward through [f]'s INSIDE pixels, then flips them to known. */
    private fun march(f: ByteArray, t: FloatArray, heap: Heap, rows: Int, cols: Int, negate: Boolean) {
        while (true) {
            val e = heap.poll() ?: break
            f[e.i * cols + e.j] = if (negate) CHANGE else KNOWN
            for (q in 0 until 4) {
                val i = e.i + DI[q]
                val j = e.j + DJ[q]
                if (i <= 0 || j <= 0 || i > rows || j > cols) continue
                if (f[i * cols + j] == INSIDE) {
                    val dist = solveAround(i, j, f, t, cols)
                    t[i * cols + j] = dist
                    f[i * cols + j] = BAND
                    heap.push(i, j, dist)
                }
            }
        }
        if (negate) {
            for (k in f.indices) {
                if (f[k] == CHANGE) {
                    f[k] = KNOWN
                    t[k] = -t[k]
                }
            }
        }
    }

    private fun solveAround(i: Int, j: Int, f: ByteArray, t: FloatArray, cols: Int): Float = minOf(
        minOf(solve(i - 1, j, i, j - 1, f, t, cols), solve(i + 1, j, i, j - 1, f, t, cols)),
        minOf(solve(i - 1, j, i, j + 1, f, t, cols), solve(i + 1, j, i, j + 1, f, t, cols)),
    )

    private fun solve(i1: Int, j1: Int, i2: Int, j2: Int, f: ByteArray, t: FloatArray, cols: Int): Float {
        val a11 = t[i1 * cols + j1].toDouble()
        val a22 = t[i2 * cols + j2].toDouble()
        val m12 = minOf(a11, a22)
        val known1 = f[i1 * cols + j1] != INSIDE
        val known2 = f[i2 * cols + j2] != INSIDE
        val sol = when {
            known1 && known2 ->
                if (abs(a11 - a22) >= 1.0) 1 + m12 else (a11 + a22 + sqrt(2 - (a11 - a22) * (a11 - a22))) * 0.5
            known1 -> 1 + a11
            known2 -> 1 + a22
            else -> 1 + m12
        }
        return sol.toFloat()
    }

    private class Entry(val t: Float, val i: Int, val j: Int, val order: Int)

    /** A min-heap by time, ties by insertion order, so pops come in OpenCV's order. */
    private class Heap {
        private val queue = PriorityQueue<Entry>(compareBy<Entry> { it.t }.thenBy { it.order })
        private var next = 0
        fun push(i: Int, j: Int, t: Float) {
            queue.add(Entry(t, i, j, next++))
        }
        fun poll(): Entry? = queue.poll()
    }

    private fun queueOf(band: BooleanArray, cols: Int): Heap = Heap().apply {
        for (k in band.indices) if (band[k]) push(k / cols, k % cols, 0f)
    }

    private fun clearBorder(m: BooleanArray, rows: Int, cols: Int) {
        for (j in 0 until cols) {
            m[j] = false
            m[(rows - 1) * cols + j] = false
        }
        for (i in 0 until rows) {
            m[i * cols] = false
            m[i * cols + cols - 1] = false
        }
    }

    private fun clearBorder(m: ByteArray, rows: Int, cols: Int) {
        for (j in 0 until cols) {
            m[j] = KNOWN
            m[(rows - 1) * cols + j] = KNOWN
        }
        for (i in 0 until rows) {
            m[i * cols] = KNOWN
            m[i * cols + cols - 1] = KNOWN
        }
    }

    private const val KNOWN: Byte = 0
    private const val BAND: Byte = 1
    private const val INSIDE: Byte = 2
    private const val CHANGE: Byte = 3
    private val DI = intArrayOf(-1, 0, 1, 0)
    private val DJ = intArrayOf(0, -1, 0, 1)
}
