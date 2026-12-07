package reikai.translate.page.image

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.round
import kotlin.math.sin

/** A straight segment from ([x0], [y0]) to ([x1], [y1]). */
data class Segment(val x0: Int, val y0: Int, val x1: Int, val y1: Int)

/**
 * Long straight ink on a page, a panel's border, found as the erase found it with OpenCV: the edges of a mask by
 * `Canny`, segments in them by `HoughLinesP` (whose random visiting order comes from OpenCV's own generator and fixed
 * seed, so the same segments come out), and segments drawn back wide.
 */
object Lines {

    /** The edges of [image] (0 to 255), as `Canny(image, [low], [high])` finds them with a 3x3 Sobel. */
    fun edges(image: IntArray, width: Int, height: Int, low: Int = 50, high: Int = 150): BooleanArray {
        fun v(x: Int, y: Int) = image[y.coerceIn(0, height - 1) * width + x.coerceIn(0, width - 1)]
        val dx = IntArray(image.size)
        val dy = IntArray(image.size)
        val mag = IntArray(image.size)
        for (y in 0 until height) {
            for (x in 0 until width) {
                val gx = v(x + 1, y - 1) + 2 * v(x + 1, y) + v(x + 1, y + 1) -
                    v(x - 1, y - 1) - 2 * v(x - 1, y) - v(x - 1, y + 1)
                val gy = v(x - 1, y + 1) + 2 * v(x, y + 1) + v(x + 1, y + 1) -
                    v(x - 1, y - 1) - 2 * v(x, y - 1) - v(x + 1, y - 1)
                val i = y * width + x
                dx[i] = gx
                dy[i] = gy
                mag[i] = abs(gx) + abs(gy)
            }
        }
        fun m(x: Int, y: Int) = if (x < 0 || x >= width || y < 0 || y >= height) 0 else mag[y * width + x]
        // 0 may be an edge, 1 is not, 2 is; one pixel of 1 all round, as OpenCV's map has
        val step = width + 2
        val map = ByteArray(step * (height + 2)) { NOT }
        val stack = IntArray(map.size)
        var size = 0
        // OpenCV seeds only the first strong pixel of a run, a saving the hysteresis below makes no difference to
        for (y in 0 until height) {
            for (x in 0 until width) {
                val at = (y + 1) * step + x + 1
                val here = mag[y * width + x]
                map[at] = when {
                    here <= low || !isPeak(dx[y * width + x], dy[y * width + x], here, x, y, ::m) -> NOT
                    here > high -> EDGE.also { stack[size++] = at }
                    else -> MAYBE
                }
            }
        }
        while (size > 0) {
            val at = stack[--size]
            for (offset in intArrayOf(-1, 1, -step - 1, -step, -step + 1, step - 1, step, step + 1)) {
                if (map[at + offset] == MAYBE) {
                    map[at + offset] = EDGE
                    stack[size++] = at + offset
                }
            }
        }
        return BooleanArray(image.size) { map[(it / width + 1) * step + it % width + 1] == EDGE }
    }

    // Non-maximum suppression across the gradient, in OpenCV's fixed-point sectors
    private inline fun isPeak(xs: Int, ys: Int, m: Int, x: Int, y: Int, mag: (Int, Int) -> Int): Boolean {
        val ax = abs(xs)
        val ay = abs(ys) shl CANNY_SHIFT
        val tg22x = ax * TG22
        if (ay < tg22x) return m > mag(x - 1, y) && m >= mag(x + 1, y)
        val tg67x = tg22x + (ax shl (CANNY_SHIFT + 1))
        if (ay > tg67x) return m > mag(x, y - 1) && m >= mag(x, y + 1)
        val s = if ((xs xor ys) < 0) -1 else 1
        return m > mag(x - s, y - 1) && m > mag(x + s, y + 1)
    }

    /**
     * Straight segments in [edges] at least [minLength] long with gaps of at most [maxGap], each backed by at least
     * [threshold] edge pixels, as `HoughLinesP(edges, 1, PI / 360, ...)` finds them, in its order.
     */
    fun segments(
        edges: BooleanArray,
        width: Int,
        height: Int,
        threshold: Int,
        minLength: Int,
        maxGap: Int,
    ): List<Segment> {
        val theta = (PI / ANGLES).toFloat()
        // OpenCV drops the angle a half turn on, which repeats the first: 360 steps of a half degree
        val numAngle = ANGLES
        val numRho = round((width + height) * 2 + 1.0).toInt()
        val trig = FloatArray(numAngle * 2) {
            val n = it / 2
            (if (it % 2 == 0) cos(n.toDouble() * theta) else sin(n.toDouble() * theta)).toFloat()
        }
        val accum = IntArray(numAngle * numRho)
        val live = edges.copyOf()
        val points = IntArray(edges.count { it })
        var count = 0
        for (i in edges.indices) if (edges[i]) points[count++] = i
        val random = OpenCvRandom()
        val found = mutableListOf<Segment>()
        fun rho(x: Int, y: Int, n: Int) =
            round((x * trig[2 * n] + y * trig[2 * n + 1]).toDouble()).toInt() + (numRho - 1) / 2
        while (count > 0) {
            val pick = random.uniform(count)
            val at = points[pick]
            points[pick] = points[count - 1]
            count--
            if (!live[at]) continue
            val j = at % width
            val i = at / width
            var best = threshold - 1
            var bestN = 0
            for (n in 0 until numAngle) {
                val value = ++accum[n * numRho + rho(j, i, n)]
                if (best < value) {
                    best = value
                    bestN = n
                }
            }
            if (best < threshold) continue
            val a = -trig[2 * bestN + 1]
            val b = trig[2 * bestN]
            val alongX = abs(a) > abs(b)
            val dx0: Int
            val dy0: Int
            val x0: Int
            val y0: Int
            if (alongX) {
                dx0 = if (a > 0) 1 else -1
                dy0 = round((b * (1 shl SHIFT) / abs(a)).toDouble()).toInt()
                x0 = j
                y0 = (i shl SHIFT) + (1 shl (SHIFT - 1))
            } else {
                dy0 = if (b > 0) 1 else -1
                dx0 = round((a * (1 shl SHIFT) / abs(b)).toDouble()).toInt()
                x0 = (j shl SHIFT) + (1 shl (SHIFT - 1))
                y0 = i
            }
            fun pixel(x: Int, y: Int) = if (alongX) Point(x, y shr SHIFT) else Point(x shr SHIFT, y)
            val ends = arrayOf(Point(j, i), Point(j, i))
            for (k in 0..1) {
                var gap = 0
                var x = x0
                var y = y0
                val sx = if (k == 0) dx0 else -dx0
                val sy = if (k == 0) dy0 else -dy0
                while (true) {
                    val p = pixel(x, y)
                    if (p.x < 0 || p.x >= width || p.y < 0 || p.y >= height) break
                    if (live[p.y * width + p.x]) {
                        gap = 0
                        ends[k] = p
                    } else if (++gap > maxGap) {
                        break
                    }
                    x += sx
                    y += sy
                }
            }
            val good = abs(ends[1].x - ends[0].x) >= minLength || abs(ends[1].y - ends[0].y) >= minLength
            for (k in 0..1) {
                var x = x0
                var y = y0
                val sx = if (k == 0) dx0 else -dx0
                val sy = if (k == 0) dy0 else -dy0
                while (true) {
                    val p = pixel(x, y)
                    val index = p.y * width + p.x
                    if (live[index]) {
                        if (good) for (n in 0 until numAngle) accum[n * numRho + rho(p.x, p.y, n)]--
                        live[index] = false
                    }
                    if (p == ends[k]) break
                    x += sx
                    y += sy
                }
            }
            if (good) found += Segment(ends[0].x, ends[0].y, ends[1].x, ends[1].y)
        }
        return found
    }

    /**
     * [segment] drawn into [target] as line(..., [thickness]) draws it, round ends included: every pixel whose centre
     * lies within reach of it. OpenCV rasterises a thick line as a polygon in fixed point, which this matches to within
     * a pixel along the edges rather than exactly.
     */
    fun draw(target: BooleanArray, width: Int, height: Int, segment: Segment, thickness: Int) {
        // OpenCV's fixed-point polygon reaches half a pixel past half the thickness: 5 wide covers 7 rows
        val r = ((thickness + 1) / 2).toDouble()
        val (x0, y0, x1, y1) = segment
        val lx = x1 - x0.toDouble()
        val ly = y1 - y0.toDouble()
        val length2 = lx * lx + ly * ly
        val pad = thickness / 2 + 2
        for (y in maxOf(0, minOf(y0, y1) - pad)..minOf(height - 1, maxOf(y0, y1) + pad)) {
            for (x in maxOf(0, minOf(x0, x1) - pad)..minOf(width - 1, maxOf(x0, x1) + pad)) {
                val t = if (length2 == 0.0) 0.0 else (((x - x0) * lx + (y - y0) * ly) / length2).coerceIn(0.0, 1.0)
                if (hypot(x - (x0 + t * lx), y - (y0 + t * ly)) <= r) target[y * width + x] = true
            }
        }
    }

    // OpenCV's RNG: multiply-with-carry from the seed HoughLinesP gives it, all ones
    private class OpenCvRandom {
        private var state = ULong.MAX_VALUE

        fun uniform(bound: Int): Int {
            state = (state and 0xFFFFFFFFu) * 4164903690u + (state shr 32)
            return ((state and 0xFFFFFFFFu) % bound.toULong()).toInt()
        }
    }

    private const val ANGLES = 360
    private const val SHIFT = 16
    private const val CANNY_SHIFT = 15
    private const val TG22 = 13573
    private const val NOT: Byte = 1
    private const val MAYBE: Byte = 0
    private const val EDGE: Byte = 2
}
