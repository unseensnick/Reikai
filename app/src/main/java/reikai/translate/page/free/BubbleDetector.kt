package reikai.translate.page.free

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtSession
import reikai.translate.page.image.Box
import reikai.translate.page.image.Raster
import reikai.translate.page.image.resample

/** comic-translate's RT-DETR detector ([reikai.translate.page.model.PageModel.BUBBLE_DETECTOR]): a page's bubbles. */
internal class BubbleDetector(private val session: OrtSession) {

    /** Each speech bubble on [page], and each box of text on its art, in its pixels. */
    fun detect(page: Raster): Detected =
        Onnx.floats(input(page), 1, 3, SIDE.toLong(), SIDE.toLong()).use { image ->
            Onnx.longs(longArrayOf(page.width.toLong(), page.height.toLong()), 1, 2).use { size ->
                session.run(mapOf("images" to image, "orig_target_sizes" to size)).use { result ->
                    val labels = (result[0] as OnnxTensor).longBuffer.let { LongArray(it.remaining()).also(it::get) }
                    val corners = (result[1] as OnnxTensor).floatBuffer.let { FloatArray(it.remaining()).also(it::get) }
                    val scores = (result[2] as OnnxTensor).floatBuffer.let { FloatArray(it.remaining()).also(it::get) }
                    Detected(
                        ofKind(BUBBLE, labels, corners, scores, page.width, page.height),
                        ofKind(ON_ART, labels, corners, scores, page.width, page.height),
                    )
                }
            }
        }

    companion object {
        const val SIDE = 640

        // The model's kinds: a bubble, text in one (unused), and text on the art, which is a balloon at times (an aged
        // page's yellowed paper)
        const val BUBBLE = 0L
        const val ON_ART = 2L
        private const val MIN_SCORE = 0.5f

        /**
         * [page] squeezed to [SIDE] square as three planes, red first, each 0 to 1, as the model was trained: resized
         * whole, never cropped, with Pillow's bilinear filter, which averages a shrunk page as the antialias does.
         */
        fun input(page: Raster): FloatArray {
            val area = SIDE * SIDE
            val out = FloatArray(3 * area)
            for ((c, shift) in intArrayOf(RED, GREEN, BLUE).withIndex()) {
                val plane = IntArray(page.argb.size) { page.argb[it] shr shift and 0xFF }
                val scaled = resample(plane, page.width, page.height, SIDE, SIDE, antialias = true)
                for (i in scaled.indices) out[c * area + i] = scaled[i] / 255f
            }
            return out
        }

        /**
         * The answers of [kind] among the model's: [labels], [boxes] (x0, y0, x1, y1 in the page's pixels, as the model
         * scales them back by the size it is given) and [scores], each scored [MIN_SCORE] or more, held to a [width] by
         * [height] page.
         */
        fun ofKind(
            kind: Long,
            labels: LongArray,
            boxes: FloatArray,
            scores: FloatArray,
            width: Int,
            height: Int,
        ): List<Box> =
            labels.indices.filter { labels[it] == kind && scores[it] >= MIN_SCORE }
                .map {
                    Box(
                        boxes[4 * it].toInt().coerceIn(0, width - 1),
                        boxes[4 * it + 1].toInt().coerceIn(0, height - 1),
                        (boxes[4 * it + 2].toInt() + 1).coerceIn(1, width),
                        (boxes[4 * it + 3].toInt() + 1).coerceIn(1, height),
                    )
                }
                .filter { it.width > 0 && it.height > 0 }
    }
}

/** A page's detected [bubbles], and its boxes of text on the art ([onArt]). */
internal class Detected(val bubbles: List<Box>, val onArt: List<Box>)
