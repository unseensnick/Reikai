package reikai.translate.page.image

import kotlin.math.abs

/** A pixel position. */
data class Point(val x: Int, val y: Int)

/**
 * A shape's outer border, as OpenCV's `findContours` with `RETR_EXTERNAL` and `CHAIN_APPROX_SIMPLE` gives it: the
 * corner points where the border turns, from its topmost-leftmost pixel. [component] is the 8-connected part of the
 * mask it bounds, which [Contours.fill] fills.
 */
class Contour(val points: List<Point>, internal val component: Int) {

    /** The area the corner points enclose, as `contourArea` measures it (pixel centres, so less than the pixel count). */
    val area: Double get() = polygonArea(points)

    /** The area of the points' convex hull, as `contourArea(convexHull(...))` measures it. */
    val hullArea: Double get() = polygonArea(hull(points))
}

object Contours {

    /** The outer contour of each 8-connected part of [mask], by its first pixel in reading order. */
    fun outer(mask: BooleanArray, width: Int, height: Int): Pair<List<Contour>, Components> {
        val parts = MaskOps.components(mask, width, height, eight = true)
        val seen = BooleanArray(parts.parts.size + 1)
        val contours = mutableListOf<Contour>()
        for (at in mask.indices) {
            val label = parts.labels[at]
            if (label == 0 || seen[label]) continue
            seen[label] = true
            contours += Contour(trace(mask, width, height, at % width, at / width), label)
        }
        return contours to parts
    }

    /** [contour]'s shape filled, holes and all, as `drawContours` with a negative thickness fills it. */
    fun fill(contour: Contour, parts: Components, width: Int, height: Int): BooleanArray =
        ShapeOps.fillHoles(BooleanArray(parts.labels.size) { parts.labels[it] == contour.component }, width, height)

    // Suzuki and Abe's border following, as OpenCV's icvFetchContour runs it for an outer border: directions 0 to 7
    // run counterclockwise from east, and a point is kept only where the direction changes
    private fun trace(mask: BooleanArray, width: Int, height: Int, x0: Int, y0: Int): List<Point> {
        fun set(x: Int, y: Int) = x in 0 until width && y in 0 until height && mask[y * width + x]
        var s = WEST
        do {
            s = (s - 1) and 7
        } while (!set(x0 + DX[s], y0 + DY[s]) && s != WEST)
        if (s == WEST) return listOf(Point(x0, y0))
        val x1 = x0 + DX[s]
        val y1 = y0 + DY[s]
        val points = mutableListOf<Point>()
        var x3 = x0
        var y3 = y0
        var previous = s xor 4
        while (true) {
            var x4: Int
            var y4: Int
            // Counterclockwise from just past the way back, to the next pixel of the shape
            do {
                s = (s + 1) and 7
                x4 = x3 + DX[s]
                y4 = y3 + DY[s]
            } while (!set(x4, y4))
            if (s != previous) {
                points += Point(x3, y3)
                previous = s
            }
            if (x4 == x0 && y4 == y0 && x3 == x1 && y3 == y1) break
            x3 = x4
            y3 = y4
            s = (s + 4) and 7
        }
        return points
    }

    private const val WEST = 4
    private val DX = intArrayOf(1, 1, 0, -1, -1, -1, 0, 1)
    private val DY = intArrayOf(0, -1, -1, -1, 0, 1, 1, 1)
}

private fun polygonArea(points: List<Point>): Double {
    var twice = 0L
    for (i in points.indices) {
        val a = points[i]
        val b = points[(i + 1) % points.size]
        twice += a.x.toLong() * b.y - b.x.toLong() * a.y
    }
    return abs(twice) / 2.0
}

// Andrew's monotone chain
private fun hull(points: List<Point>): List<Point> {
    val sorted = points.distinct().sortedWith(compareBy({ it.x }, { it.y }))
    if (sorted.size < 3) return sorted
    fun cross(o: Point, a: Point, b: Point) =
        (a.x - o.x).toLong() * (b.y - o.y) - (a.y - o.y).toLong() * (b.x - o.x)
    val lower = mutableListOf<Point>()
    for (p in sorted) {
        while (lower.size >= 2 && cross(lower[lower.size - 2], lower.last(), p) <= 0) lower.removeAt(lower.size - 1)
        lower += p
    }
    val upper = mutableListOf<Point>()
    for (p in sorted.asReversed()) {
        while (upper.size >= 2 && cross(upper[upper.size - 2], upper.last(), p) <= 0) upper.removeAt(upper.size - 1)
        upper += p
    }
    return lower.dropLast(1) + upper.dropLast(1)
}
