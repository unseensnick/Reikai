package reikai.translate.page.free

import ai.onnxruntime.OrtSession
import reikai.translate.page.StripTiles
import reikai.translate.page.free.Onnx.firstOutput
import reikai.translate.page.image.Box
import reikai.translate.page.image.Mask
import reikai.translate.page.image.MaskOps
import reikai.translate.page.image.Raster
import reikai.translate.page.image.TextBlocks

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

    /**
     * The page's lettering, with the [bubbles] found on it; a tall strip is read in page-sized tiles, as the model
     * shrinks a whole one too far.
     */
    fun detect(page: Raster, bubbles: List<Box>): Detection {
        val core = BooleanArray(page.width * page.height)
        for (rows in tiles(page.width, page.height)) {
            val tileCore = coreOf(page.rows(rows))
            for (i in tileCore.indices) if (tileCore[i]) core[rows.first * page.width + i] = true
        }
        return Detection(core, lines(core, page.width, page.height), bubbles)
    }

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

        // A strip goes in tiles of a page's shape, overlapping by a quarter width so a line a seam cuts is whole in
        // one of them
        private const val TILE = 1.5
        private const val OVERLAP = 0.25

        // OpenCV's blue, green, red order, as PaddleOCR normalises it
        private val ORDER = intArrayOf(BLUE, GREEN, RED)

        /** The page's size shrunk to fit [MAX_SIDE], each side cut down to a multiple of [STEP], as the model needs. */
        fun inputSize(width: Int, height: Int): Pair<Int, Int> {
            val scale = minOf(1.0, MAX_SIDE.toDouble() / maxOf(width, height))
            fun side(n: Int) = maxOf(STEP, (n * scale).toInt() / STEP * STEP)
            return side(width) to side(height)
        }

        /** The page at [w] by [h] as three normalised planes, blue first. */
        fun input(page: Raster, w: Int, h: Int): FloatArray = normalisedPlanes(page, w, h, ORDER)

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

        /** The rows read at once: the whole page, or a tall strip's overlapping tiles, the last flush with its end. */
        fun tiles(width: Int, height: Int): List<IntRange> {
            if (!StripTiles.isStrip(width, height)) return listOf(0 until height)
            val tile = (TILE * width).toInt()
            val step = tile - (OVERLAP * width).toInt()
            val starts = (0 until height - tile step step).toMutableList()
            starts += height - tile
            return starts.distinct().map { it until it + tile }
        }
    }
}
