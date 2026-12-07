package reikai.translate.page.free

import reikai.translate.page.image.Raster
import reikai.translate.page.image.resample

/** ImageNet's mean and spread, which both the text detector and SAM normalise by, in the order each takes its planes. */
internal val IMAGENET_MEAN = floatArrayOf(0.485f, 0.456f, 0.406f)
internal val IMAGENET_STD = floatArrayOf(0.229f, 0.224f, 0.225f)

/** ARGB's bit shifts for each colour, to name a model's plane order: [BLUE, GREEN, RED] is OpenCV's. */
internal const val RED = 16
internal const val GREEN = 8
internal const val BLUE = 0

/**
 * [page] scaled to [w] by [h] as OpenCV's INTER_LINEAR scales it, as three planes whose colours [order] picks, each
 * value taken to (value / 255 - mean) / spread by ImageNet's figures in that same order.
 */
internal fun normalisedPlanes(page: Raster, w: Int, h: Int, order: IntArray): FloatArray {
    val out = FloatArray(3 * w * h)
    for (c in 0..2) {
        val plane = IntArray(page.argb.size) { page.argb[it] shr order[c] and 0xFF }
        val scaled = resample(plane, page.width, page.height, w, h, antialias = false)
        for (i in scaled.indices) out[c * w * h + i] = (scaled[i] / 255f - IMAGENET_MEAN[c]) / IMAGENET_STD[c]
    }
    return out
}
