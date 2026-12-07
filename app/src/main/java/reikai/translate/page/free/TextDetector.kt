package reikai.translate.page.free

import ai.onnxruntime.OrtSession
import reikai.translate.page.free.Onnx.firstOutput
import reikai.translate.page.image.Box
import reikai.translate.page.image.MaskOps
import reikai.translate.page.image.Raster
import reikai.translate.page.image.TextBlocks
import reikai.translate.page.image.resample

/** PaddleOCR's PP-OCRv5 text detector: a box around the core of each line of lettering on a page. */
internal class TextDetector(private val session: OrtSession) {

    fun lines(page: Raster): List<Box> {
        val (w, h) = inputSize(page.width, page.height)
        val (prob, shape) = Onnx.floats(input(page, w, h), 1, 3, h.toLong(), w.toLong()).use {
            session.firstOutput(mapOf("x" to it))
        }
        return lines(prob, shape[3].toInt(), shape[2].toInt(), page.width, page.height)
    }

    companion object {
        private const val MAX_SIDE = 1536
        private const val STEP = 32
        private const val THRESHOLD = 0.3f

        // ImageNet's mean and spread, applied to the channels in OpenCV's blue, green, red order as PaddleOCR does
        private val MEAN = floatArrayOf(0.485f, 0.456f, 0.406f)
        private val STD = floatArrayOf(0.229f, 0.224f, 0.225f)

        /** The page's size shrunk to fit [MAX_SIDE], each side cut down to a multiple of [STEP], as the model needs. */
        fun inputSize(width: Int, height: Int): Pair<Int, Int> {
            val scale = minOf(1.0, MAX_SIDE.toDouble() / maxOf(width, height))
            fun side(n: Int) = maxOf(STEP, (n * scale).toInt() / STEP * STEP)
            return side(width) to side(height)
        }

        /** The page at [w] by [h] as three normalised planes, blue first. */
        fun input(page: Raster, w: Int, h: Int): FloatArray {
            val out = FloatArray(3 * w * h)
            for (c in 0..2) {
                val shift = c * 8 // blue is the low byte of ARGB
                val plane = IntArray(page.argb.size) { page.argb[it] shr shift and 0xFF }
                val scaled = resample(plane, page.width, page.height, w, h, antialias = false)
                for (i in scaled.indices) out[c * w * h + i] = (scaled[i] / 255f - MEAN[c]) / STD[c]
            }
            return out
        }

        /** The lines in the model's [prob] map of [w] by [h], as boxes on a page of [width] by [height]. */
        fun lines(prob: FloatArray, w: Int, h: Int, width: Int, height: Int): List<Box> {
            val text = BooleanArray(prob.size) { prob[it] > THRESHOLD }
            val core = MaskOps.resizeNearest(text, w, h, width, height)
            return MaskOps.components(core, width, height, eight = true).parts
                .filter { it.pixels > TextBlocks.MIN_LINE_PIXELS }
                .map { it.box }
        }
    }
}
