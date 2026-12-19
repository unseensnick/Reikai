package reikai.translate.page.image

import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Which way a run of lettering goes, from its ink alone: [angle] is its reading direction in degrees as a canvas turns
 * (0 across to the right, 90 straight down), [length] its extent along that direction and [thickness] across it, both
 * about the middle ([midX], [midY]).
 */
data class TextAxis(
    val angle: Double,
    val midX: Double,
    val midY: Double,
    val length: Double,
    val thickness: Double,
) {
    /** Whether it runs down the page, a column, rather than across it. */
    val down get() = angle > 45.0

    companion object {
        // A blob as long one way as the other has no direction of its own; it is taken to run across
        private const val ELONGATED = 1.5

        /** The axis of [ink], page indices on a page [width] wide; null for no ink. */
        fun of(ink: IntArray, width: Int): TextAxis? {
            if (ink.isEmpty()) return null
            var sx = 0.0
            var sy = 0.0
            for (p in ink) {
                sx += p % width
                sy += p / width
            }
            val mx = sx / ink.size
            val my = sy / ink.size
            var xx = 0.0
            var yy = 0.0
            var xy = 0.0
            for (p in ink) {
                val dx = p % width - mx
                val dy = p / width - my
                xx += dx * dx
                yy += dy * dy
                xy += dx * dy
            }
            // The principal axis of the pixels' spread: the direction they reach furthest along
            val half = (xx + yy) / 2
            val spread = sqrt(((xx - yy) / 2) * ((xx - yy) / 2) + xy * xy)
            val major = half + spread
            val minor = half - spread
            var theta = Math.toDegrees(0.5 * atan2(2 * xy, xx - yy))
            if (minor > 0 && major / minor < ELONGATED * ELONGATED) theta = 0.0
            // Read across left to right, down top to bottom: the direction with x forward, or y forward when upright
            if (theta <= -45.0) theta += 180.0
            val rad = Math.toRadians(theta)
            val ux = cos(rad)
            val uy = sin(rad)
            var lo = Double.MAX_VALUE
            var hi = -Double.MAX_VALUE
            var near = Double.MAX_VALUE
            var far = -Double.MAX_VALUE
            for (p in ink) {
                val dx = p % width - mx
                val dy = p / width - my
                val along = dx * ux + dy * uy
                val across = -dx * uy + dy * ux
                lo = minOf(lo, along)
                hi = maxOf(hi, along)
                near = minOf(near, across)
                far = maxOf(far, across)
            }
            val midAlong = (lo + hi) / 2
            val midAcross = (near + far) / 2
            return TextAxis(
                angle = theta,
                midX = mx + midAlong * ux - midAcross * uy,
                midY = my + midAlong * uy + midAcross * ux,
                length = hi - lo + 1,
                thickness = far - near + 1,
            )
        }
    }
}
