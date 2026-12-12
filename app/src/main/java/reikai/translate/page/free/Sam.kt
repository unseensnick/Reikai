package reikai.translate.page.free

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtSession
import reikai.translate.page.free.Onnx.outputs
import reikai.translate.page.image.Box
import reikai.translate.page.image.Mask
import reikai.translate.page.image.Point
import reikai.translate.page.image.Raster
import reikai.translate.page.image.resample

/**
 * SAM 2.1 tiny (Apache-2.0), which cuts out a shape on a page from a box around it or a point on it: the erase finds
 * each bubble with it. The page is embedded once; every prompt on it reuses the embedding.
 */
internal class Sam(private val encoder: OrtSession, private val decoder: OrtSession) {

    /** A page's embedding, held until closed. */
    inner class Page(val width: Int, val height: Int, internal val embeddings: List<OnnxTensor>) : AutoCloseable {
        override fun close() = embeddings.forEach(OnnxTensor::close)
    }

    fun embed(page: Raster): Page {
        val embedded = Onnx.floats(input(page), 1, 3, SIZE.toLong(), SIZE.toLong()).use {
            encoder.outputs(mapOf("pixel_values" to it), EMBEDDINGS)
        }
        return Page(page.width, page.height, embedded.map { (values, shape) -> Onnx.floats(values, *shape) })
    }

    /** The shape [box] surrounds, the mask SAM rates best, the only one brought to the page. */
    fun box(page: Page, box: Box): Mask {
        val (scores, logits) = decode(page, Prompt.box(box, page.width, page.height))
        return Mask.page(page.width, page.height, logits.mask(scores.indices.maxBy { scores[it] }))
    }

    /**
     * The shape [point] lies on: the largest mask under a quarter of the page, as a point can pick out a whole panel.
     * Each is brought to the page to be measured, and only the one leading so far is held.
     */
    fun point(page: Page, point: Point): Mask {
        val logits = decode(page, Prompt.point(point, page.width, page.height)).second
        val masks = (0 until logits.count).asSequence().map { logits.mask(it) }
        return Mask.page(page.width, page.height, largestBelow(masks, QUARTER * page.width * page.height))
    }

    private fun decode(page: Page, prompt: Prompt): Pair<FloatArray, Logits> {
        val tensors = listOf(
            Onnx.floats(prompt.points, 1, 1, prompt.points.size / 2L, 2),
            Onnx.longs(LongArray(prompt.points.size / 2) { 1 }, 1, 1, prompt.points.size / 2L),
            Onnx.floats(prompt.box, 1, prompt.box.size / 4L, 4),
        )
        val outputs = try {
            val inputs =
                mapOf("input_points" to tensors[0], "input_labels" to tensors[1], "input_boxes" to tensors[2]) +
                    page.embeddings.mapIndexed { i, tensor -> "image_embeddings.$i" to tensor }
            decoder.outputs(inputs, 2)
        } finally {
            tensors.forEach(OnnxTensor::close)
        }
        val (scores, _) = outputs[0]
        val (logits, shape) = outputs[1]
        return scores to Logits(logits, shape, page.width, page.height)
    }

    /** The decoder's low-resolution masks (shape `[1, 1, n, h, w]`), each brought to a [width] by [height] page on ask. */
    class Logits(private val values: FloatArray, shape: LongArray, private val width: Int, private val height: Int) {
        val count = shape[2].toInt()
        private val h = shape[3].toInt()
        private val w = shape[4].toInt()

        /** Mask [k] at the page's size, cut at 0. */
        fun mask(k: Int): BooleanArray {
            val scaled = resample(values.copyOfRange(k * w * h, (k + 1) * w * h), w, h, width, height)
            return BooleanArray(scaled.size) { scaled[it] > 0f }
        }
    }

    /** A prompt's tensors in SAM's 1024 square: a box, or a point with no box. */
    class Prompt(val points: FloatArray, val box: FloatArray) {
        companion object {
            fun box(box: Box, width: Int, height: Int) = Prompt(
                FloatArray(0),
                floatArrayOf(sx(box.left, width), sy(box.top, height), sx(box.right, width), sy(box.bottom, height)),
            )

            fun point(point: Point, width: Int, height: Int) =
                Prompt(floatArrayOf(sx(point.x, width), sy(point.y, height)), FloatArray(0))

            private fun sx(x: Int, width: Int) = x * SIZE.toFloat() / width
            private fun sy(y: Int, height: Int) = y * SIZE.toFloat() / height
        }
    }

    companion object {
        const val SIZE = 1024
        private const val EMBEDDINGS = 3
        private const val QUARTER = 0.25f

        private val ORDER = intArrayOf(RED, GREEN, BLUE)

        /** The page squeezed to [SIZE] square as three normalised planes, red first. */
        fun input(page: Raster): FloatArray = normalisedPlanes(page, SIZE, SIZE, ORDER)

        /**
         * The largest of [masks] smaller than [limit] pixels, or the largest of all where none is; of two the same size,
         * the first. Taken one at a time, so only the one leading so far is held.
         */
        fun largestBelow(masks: Sequence<BooleanArray>, limit: Float): BooleanArray {
            var best: BooleanArray? = null
            var bestSize = 0
            var bestFits = false
            for (mask in masks) {
                val size = mask.count { it }
                val fits = size < limit
                if (best == null || (fits && !bestFits) || (fits == bestFits && size > bestSize)) {
                    best = mask
                    bestSize = size
                    bestFits = fits
                }
            }
            return requireNotNull(best) { "no masks" }
        }
    }
}
