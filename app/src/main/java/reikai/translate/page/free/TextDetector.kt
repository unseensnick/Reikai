package reikai.translate.page.free

import ai.onnxruntime.OrtSession
import reikai.translate.page.PageRead
import reikai.translate.page.StripTiles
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
internal class TextDetector(
    /** The model run over a [w] by [h] page's [input]: its probability map, with the map's shape. */
    private val model: (input: FloatArray, w: Int, h: Int) -> Pair<FloatArray, LongArray>,
    private val threshold: Float = THRESHOLD,
) {

    /** A page's lettering and [bubbles], a strip's read in the tiles [StripTiles] cuts it into. */
    fun detecting(bubbles: (Raster) -> List<Box>): (Raster) -> Detection = detecting(::coverOf, bubbles)

    // A strip, or a strip tile's read window over two widths tall, is detected in the tiles StripTiles cuts, the one
    // rule a strip is tiled by: a window takes two runs at most. Tiles cut to the model's side would read 1,024 to
    // 1,600 px wide strips unshrunk at up to three times the runs, a gain no recorded page has measured
    private fun coverOf(page: Raster): BooleanArray {
        val tiles = StripTiles.rows(page)
        if (tiles.size == 1) return coreOf(page)
        val reads = tiles.map { rows ->
            PageRead(emptyList(), coreOf(page.rows(StripTiles.readRows(rows, page.width, page.height))))
        }
        return StripTiles.joined(reads, tiles, page.width, page.height).core
    }

    private fun coreOf(page: Raster): BooleanArray {
        val (w, h) = inputSize(page.width, page.height)
        val (prob, shape) = model(input(page, w, h), w, h)
        return core(prob, shape[3].toInt(), shape[2].toInt(), page.width, page.height, threshold)
    }

    companion object {
        /** The longest side the model reads a page at; a larger page is shrunk to it. */
        private const val MAX_SIDE = 1536
        private const val STEP = 32
        const val THRESHOLD = 0.3f

        // OpenCV's blue, green, red order, as PaddleOCR normalises it, by ImageNet's mean and spread in that order
        private val ORDER = intArrayOf(BLUE, GREEN, RED)
        private val MEAN = floatArrayOf(0.485f, 0.456f, 0.406f)
        private val STD = floatArrayOf(0.229f, 0.224f, 0.225f)

        /**
         * A page's lettering and bubbles, by the two detectors over the sessions [session] opens: the one composition
         * the phone reader and the engine-led reads share.
         */
        fun detecting(session: (PageModel) -> OrtSession, threshold: Float): (Raster) -> Detection {
            val model = session(PageModel.TEXT_DETECTOR)
            val text = TextDetector({ input, w, h ->
                Onnx.floats(input, 1, 3, h.toLong(), w.toLong()).use { model.firstOutput(mapOf("x" to it)) }
            }, threshold)
            val bubbles = BubbleDetector(session(PageModel.BUBBLE_DETECTOR))
            return text.detecting { bubbles.detect(it).bubbles }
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
