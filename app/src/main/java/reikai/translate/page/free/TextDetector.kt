package reikai.translate.page.free

import ai.onnxruntime.OrtSession
import reikai.translate.page.free.Onnx.firstOutput
import reikai.translate.page.image.BLUE
import reikai.translate.page.image.Box
import reikai.translate.page.image.GREEN
import reikai.translate.page.image.Mask
import reikai.translate.page.image.MaskOps
import reikai.translate.page.image.RED
import reikai.translate.page.image.Raster
import reikai.translate.page.image.TextBlocks
import reikai.translate.page.image.normalisedPlanes
import reikai.translate.page.model.PageModel

/**
 * What the detectors found on a page: the [core] of its lettering, pixel by pixel, a box round each line of it, and
 * each speech bubble's box ([BubbleDetector]).
 */
class Detection(val core: BooleanArray, val lines: List<Box>, val bubbles: List<Box>)

/**
 * PaddleOCR's PP-OCRv5 text detector: where the lettering on a page is. [threshold] is how sure the model must be that
 * a pixel is lettering; lower finds fainter text, and more art with it.
 */
internal class TextDetector(private val session: OrtSession, private val threshold: Float = THRESHOLD) {

    private fun coreOf(page: Raster): BooleanArray {
        val (w, h) = inputSize(page.width, page.height)
        val (prob, shape) = Onnx.floats(input(page, w, h), 1, 3, h.toLong(), w.toLong()).use {
            session.firstOutput(mapOf("x" to it))
        }
        return core(prob, shape[3].toInt(), shape[2].toInt(), page.width, page.height, threshold)
    }

    companion object {
        private const val MAX_SIDE = 1536
        private const val STEP = 32
        const val THRESHOLD = 0.3f

        // OpenCV's blue, green, red order, as PaddleOCR normalises it, by ImageNet's mean and spread in that order
        private val ORDER = intArrayOf(BLUE, GREEN, RED)
        private val MEAN = floatArrayOf(0.485f, 0.456f, 0.406f)
        private val STD = floatArrayOf(0.229f, 0.224f, 0.225f)

        /**
         * A page's lettering and bubbles, by the two detectors over the sessions [session] opens: the one composition
         * the phone reader and the engine-led reads share. A strip reaches it already cut by StripTiles, which is the
         * only place a strip is tiled, so each raster is read whole.
         */
        fun detecting(session: (PageModel) -> OrtSession, threshold: Float): (Raster) -> Detection {
            val text = TextDetector(session(PageModel.TEXT_DETECTOR), threshold)
            val bubbles = BubbleDetector(session(PageModel.BUBBLE_DETECTOR))
            return detecting(text::coreOf) { bubbles.detect(it).bubbles }
        }

        /** A page's lettering [core] and [bubbles] as one [Detection], each line boxed from the core. */
        fun detecting(core: (Raster) -> BooleanArray, bubbles: (Raster) -> List<Box>): (Raster) -> Detection = { page ->
            val found = core(page)
            Detection(found, lines(found, page.width, page.height), bubbles(page))
        }

        /** The page's size shrunk to fit [MAX_SIDE], each side cut down to a multiple of [STEP], as the model needs. */
        fun inputSize(width: Int, height: Int): Pair<Int, Int> {
            val scale = minOf(1.0, MAX_SIDE.toDouble() / maxOf(width, height))
            fun side(n: Int) = maxOf(STEP, (n * scale).toInt() / STEP * STEP)
            return side(width) to side(height)
        }

        /** The page at [w] by [h] as three normalised planes, blue first. */
        fun input(page: Raster, w: Int, h: Int): FloatArray =
            normalisedPlanes(page, w, h, ORDER, antialias = false, MEAN, STD)

        /** The model's [prob] map of [w] by [h] cut at [threshold] and brought to a page of [width] by [height]. */
        fun core(
            prob: FloatArray,
            w: Int,
            h: Int,
            width: Int,
            height: Int,
            threshold: Float = THRESHOLD,
        ): BooleanArray =
            MaskOps.resizeNearest(BooleanArray(prob.size) { prob[it] > threshold }, w, h, width, height)

        /** A box round each line of [core], specks dropped. */
        fun lines(core: BooleanArray, width: Int, height: Int): List<Box> =
            MaskOps.components(Mask.page(width, height, core), eight = true).parts
                .filter { it.pixels > TextBlocks.MIN_LINE_PIXELS }
                .map { it.box }
    }
}
