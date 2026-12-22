package reikai.translate.page.image

/** ARGB's bit shifts for each colour, to name a plane order: [BLUE, GREEN, RED] is OpenCV's. */
internal const val RED = 16
internal const val GREEN = 8
internal const val BLUE = 0

/** The page's 0 to 255 values of the colour at [shift]. */
internal fun Raster.plane(shift: Int): IntArray = IntArray(argb.size) { argb[it] shr shift and 0xFF }

/**
 * [page] scaled to [w] by [h] by [resample] with [antialias], as three planes whose colours [order] picks, each value
 * taken to (value / 255 - mean) / spread by [mean] and [std] in that same order. Every phone model's colour input is
 * made here, so a fix to its rounding or channel order reaches them all.
 */
internal fun normalisedPlanes(
    page: Raster,
    w: Int,
    h: Int,
    order: IntArray,
    antialias: Boolean,
    mean: FloatArray,
    std: FloatArray,
): FloatArray {
    val out = FloatArray(3 * w * h)
    for (c in 0..2) {
        val scaled = resample(page.plane(order[c]), page.width, page.height, w, h, antialias)
        for (i in scaled.indices) out[c * w * h + i] = (scaled[i] / 255f - mean[c]) / std[c]
    }
    return out
}
