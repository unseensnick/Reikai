package reikai.translate.page.free

import ai.onnxruntime.OrtSession
import reikai.translate.page.free.Onnx.firstOutput
import reikai.translate.page.image.Box
import reikai.translate.page.image.Raster
import reikai.translate.page.image.resample

/**
 * PaddleOCR's PP-OCRv5 text recogniser (Apache-2.0): a line of lettering read at a time, a column turned on its side
 * first, as Check readings' vote reads it. Its classes are a blank, [characters], then a space.
 */
internal class TextRecogniser(private val session: OrtSession, private val characters: List<String>) {

    /** The lettering of [lines], one stretch's lines on [page], read in reading order and joined. */
    fun read(page: Raster, lines: List<Box>): String = inReadingOrder(lines).joinToString("") { line ->
        val (planes, width) = input(page, line)
        val (scores, shape) = Onnx.floats(planes, 1, 3, HEIGHT.toLong(), width.toLong()).use {
            session.firstOutput(mapOf("x" to it))
        }
        decode(scores, steps = shape[1].toInt(), classes = shape[2].toInt(), characters)
    }

    companion object {
        const val HEIGHT = 48
        private const val MIN_WIDTH = 16

        // ARGB's blue, green and red, as OpenCV holds a page and PaddleOCR reads it
        private val ORDER = intArrayOf(BLUE, GREEN, RED)

        /** Columns right to left when most lines stand upright, as Japanese runs; rows top to bottom otherwise. */
        fun inReadingOrder(lines: List<Box>): List<Box> {
            val vertical = lines.count { it.upright } >= lines.size / 2f
            return if (vertical) lines.sortedBy { -it.left } else lines.sortedBy { it.top }
        }

        /**
         * [line] as the model reads it: grown past the detector's core, which marks about three quarters of a glyph,
         * turned on its side when upright, scaled to [HEIGHT] by OpenCV's INTER_LINEAR, and its blue, green and red
         * planes taken to -1..1. Returns the planes and their width.
         */
        fun input(page: Raster, line: Box): Pair<FloatArray, Int> {
            val pad = (0.35f * minOf(line.width, line.height)).toInt() + 2
            val left = (line.left - pad).coerceAtLeast(0)
            val top = (line.top - pad).coerceAtLeast(0)
            val right = (line.right + pad).coerceAtMost(page.width)
            val bottom = (line.bottom + pad).coerceAtMost(page.height)
            var w = right - left
            var h = bottom - top
            var pixels = IntArray(w * h) { page.argb[(top + it / w) * page.width + left + it % w] }
            if (line.upright) {
                // A quarter turn anticlockwise, as numpy's rot90, so the column reads left to right
                val turned = IntArray(w * h) { pixels[(it % h) * w + (w - 1 - it / h)] }
                pixels = turned
                w = h.also { h = w }
            }
            val width = maxOf(MIN_WIDTH, w * HEIGHT / h)
            val out = FloatArray(3 * HEIGHT * width)
            for (c in 0..2) {
                val plane = IntArray(pixels.size) { pixels[it] shr ORDER[c] and 0xFF }
                val scaled = resample(plane, w, h, width, HEIGHT, antialias = false)
                for (i in scaled.indices) out[c * HEIGHT * width + i] = (scaled[i] / 255f - 0.5f) / 0.5f
            }
            return out to width
        }

        /** The best class at each of [steps], a run of one class read once and the blank between runs dropped. */
        fun decode(scores: FloatArray, steps: Int, classes: Int, characters: List<String>): String {
            val out = StringBuilder()
            var previous = BLANK
            for (t in 0 until steps) {
                var best = 0
                for (k in 1 until classes) if (scores[t * classes + k] > scores[t * classes + best]) best = k
                if (best != BLANK && best != previous) out.append(characters.getOrElse(best - 1) { " " })
                previous = best
            }
            return out.toString()
        }

        private const val BLANK = 0

        private val Box.upright get() = height > 1.5f * width
    }
}
