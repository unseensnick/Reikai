package reikai.translate.page.letter

import reikai.translate.page.image.Box
import kotlin.math.pow

/**
 * The colours of lettering drawn into the art, as 0xRRGGBB, so its English can be set in them: the glyphs' [fill], the
 * [rim] round them and the [glow] past that.
 */
data class DrawnStyle(val fill: Int, val rim: Int, val glow: Int) {

    /**
     * This style where it reads on a ground of [ground]'s colour: a rim contrasting with the ground by [MIN_CONTRAST] is
     * kept; otherwise the rim turns black or white, whichever stands out more there, and the fill the other, so the
     * English stays readable on any art. The glow follows the rim. A fill too close to a kept rim turns black or white
     * against it.
     */
    fun readableOn(ground: Int): DrawnStyle {
        if (contrast(rim, ground) >= MIN_CONTRAST) {
            if (contrast(fill, rim) >= MIN_CONTRAST) return this
            return copy(fill = if (contrast(BLACK, rim) >= contrast(WHITE, rim)) BLACK else WHITE)
        }
        val rim = if (contrast(BLACK, ground) >= contrast(WHITE, ground)) BLACK else WHITE
        return DrawnStyle(fill = if (rim == BLACK) WHITE else BLACK, rim = rim, glow = rim)
    }

    companion object {
        const val BLACK = 0x000000
        const val WHITE = 0xFFFFFF

        /** The ratio WCAG asks of large text against its ground. */
        const val MIN_CONTRAST = 3.0

        // The rim is the ring this far out of the ink, the glow the ring past it
        private const val RIM = 3
        private const val GLOW = 8

        /** Plain lettering where nothing could be sampled: black, rimmed in white. */
        val PLAIN = DrawnStyle(BLACK, WHITE, WHITE)

        /**
         * The style of the lettering whose [ink] (page indices) sits on [argb], a page [width] by [height]: the ink's
         * half that stands apart from its rim is the fill, the rim's mean the rim, and the glow's mean the glow.
         */
        fun of(argb: IntArray, width: Int, height: Int, ink: IntArray): DrawnStyle {
            if (ink.isEmpty()) return PLAIN
            var left = width
            var top = height
            var right = 0
            var bottom = 0
            for (p in ink) {
                left = minOf(left, p % width)
                right = maxOf(right, p % width)
                top = minOf(top, p / width)
                bottom = maxOf(bottom, p / width)
            }
            left = maxOf(0, left - GLOW)
            top = maxOf(0, top - GLOW)
            right = minOf(width - 1, right + GLOW)
            bottom = minOf(height - 1, bottom + GLOW)
            val w = right - left + 1
            val h = bottom - top + 1
            val near = distances(ink, width, left, top, w, h)
            val rimMean = Mean()
            val glowMean = Mean()
            for (y in 0 until h) {
                for (x in 0 until w) {
                    val d = near[y * w + x]
                    val c = argb[(top + y) * width + left + x]
                    if (d in 1..RIM) {
                        rimMean.add(c)
                    } else if (d in RIM + 1..GLOW) {
                        glowMean.add(c)
                    }
                }
            }
            if (rimMean.n == 0) return PLAIN
            val rim = rimMean.colour()
            // The detector's ink can take in some rim; the fill is the half of it furthest from the rim
            val sorted = ink.map { argb[it] }.sortedBy { luminance(it) }
            val dark = Mean().apply { sorted.take((sorted.size + 1) / 2).forEach(::add) }.colour()
            val light = Mean().apply { sorted.drop(sorted.size / 2).forEach(::add) }.colour()
            val fill = if (contrast(dark, rim) >= contrast(light, rim)) dark else light
            return DrawnStyle(fill, rim, if (glowMean.n == 0) rim else glowMean.colour())
        }

        /** The mean colour of [argb], a page [width] wide, over [box]: the ground a note is set on. */
        fun groundOf(argb: IntArray, width: Int, box: Box): Int {
            val mean = Mean()
            for (y in box.top until box.bottom) for (x in box.left until box.right) mean.add(argb[y * width + x])
            return mean.colour()
        }

        /** WCAG's contrast ratio of two colours, 1 to 21. */
        fun contrast(a: Int, b: Int): Double {
            val la = luminance(a)
            val lb = luminance(b)
            return (maxOf(la, lb) + 0.05) / (minOf(la, lb) + 0.05)
        }

        /** WCAG's relative luminance of a colour, 0 to 1. */
        fun luminance(c: Int): Double {
            fun channel(v: Int): Double {
                val s = v / 255.0
                return if (s <= 0.03928) s / 12.92 else ((s + 0.055) / 1.055).pow(2.4)
            }
            return 0.2126 * channel(c shr 16 and 0xFF) + 0.7152 * channel(c shr 8 and 0xFF) +
                0.0722 * channel(c and 0xFF)
        }

        // Each pixel's chessboard distance to the ink in a w by h window at (left, top), 0 on it, GLOW + 1 past reach
        private fun distances(ink: IntArray, width: Int, left: Int, top: Int, w: Int, h: Int): IntArray {
            val far = GLOW + 1
            val d = IntArray(w * h) { far }
            for (p in ink) d[(p / width - top) * w + p % width - left] = 0
            for (y in 0 until h) {
                for (x in 0 until w) {
                    var v = d[y * w + x]
                    if (x > 0) v = minOf(v, d[y * w + x - 1] + 1)
                    if (y > 0) {
                        v = minOf(v, d[(y - 1) * w + x] + 1)
                        if (x > 0) v = minOf(v, d[(y - 1) * w + x - 1] + 1)
                        if (x < w - 1) v = minOf(v, d[(y - 1) * w + x + 1] + 1)
                    }
                    d[y * w + x] = v
                }
            }
            for (y in h - 1 downTo 0) {
                for (x in w - 1 downTo 0) {
                    var v = d[y * w + x]
                    if (x < w - 1) v = minOf(v, d[y * w + x + 1] + 1)
                    if (y < h - 1) {
                        v = minOf(v, d[(y + 1) * w + x] + 1)
                        if (x < w - 1) v = minOf(v, d[(y + 1) * w + x + 1] + 1)
                        if (x > 0) v = minOf(v, d[(y + 1) * w + x - 1] + 1)
                    }
                    d[y * w + x] = v
                }
            }
            return d
        }
    }

    private class Mean {
        var n = 0
        private var r = 0L
        private var g = 0L
        private var b = 0L

        fun add(c: Int) {
            r += c shr 16 and 0xFF
            g += c shr 8 and 0xFF
            b += c and 0xFF
            n++
        }

        fun colour() = if (n == 0) BLACK else ((r / n).toInt() shl 16) or ((g / n).toInt() shl 8) or (b / n).toInt()
    }
}
