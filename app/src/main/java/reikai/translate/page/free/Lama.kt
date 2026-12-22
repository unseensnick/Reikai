package reikai.translate.page.free

import ai.onnxruntime.OrtSession
import reikai.translate.page.free.Onnx.firstOutput
import reikai.translate.page.image.PLAIN_MEAN
import reikai.translate.page.image.PLAIN_STD
import reikai.translate.page.image.normalised

/**
 * LaMa tuned on manga, which draws the art back into a hole from what surrounds it. Its input size is left open, so
 * a patch is only as big as its holes need, each side a multiple of 32 for its Fourier layers.
 */
internal class Lama(private val session: OrtSession) {

    /** The red, green and blue [planes] (0 to 255) of a [width] by [height] patch with [hole] drawn in, the same way. */
    fun fill(planes: Array<IntArray>, hole: BooleanArray, width: Int, height: Int): Array<IntArray> {
        require(width % ALIGN == 0 && height % ALIGN == 0) { "patch $width x $height is not in steps of $ALIGN" }
        val area = width * height
        val image = input(planes)
        val mask = FloatArray(area) { if (hole[it]) 1f else 0f }
        val (drawn, _) = Onnx.floats(image, 1, 3, height.toLong(), width.toLong()).use { i ->
            Onnx.floats(mask, 1, 1, height.toLong(), width.toLong()).use { m ->
                session.firstOutput(mapOf("image" to i, "mask" to m))
            }
        }
        // Its answer is 0 to 255 already; cut to whole values as the spike's uint8 cast cuts them
        return Array(3) { c -> IntArray(area) { drawn[c * area + it].coerceIn(0f, 255f).toInt() } }
    }

    companion object {
        const val ALIGN = 32

        /** The red, green and blue [planes] as LaMa reads them, 0 to 1. */
        fun input(planes: Array<IntArray>) = normalised(planes.asList(), PLAIN_MEAN, PLAIN_STD)
    }
}
