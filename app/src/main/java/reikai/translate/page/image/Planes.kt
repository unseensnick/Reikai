package reikai.translate.page.image

/** ARGB's bit shifts for each colour, to name a plane order: [BLUE, GREEN, RED] is OpenCV's. */
internal const val RED = 16
internal const val GREEN = 8
internal const val BLUE = 0

/** The page's 0 to 255 values of the colour at [shift]. */
internal fun Raster.plane(shift: Int): IntArray = IntArray(argb.size) { argb[it] shr shift and 0xFF }

/**
 * [page] scaled to [w] by [h] by [resample] with [antialias], as three planes whose colours [order] picks, each
 * [normalised] by [mean] and [std] in that same order.
 */
internal fun normalisedPlanes(
    page: Raster,
    w: Int,
    h: Int,
    order: IntArray,
    antialias: Boolean,
    mean: FloatArray,
    std: FloatArray,
): FloatArray = normalised(
    List(3) { c -> resample(page.plane(order[c]), page.width, page.height, w, h, antialias) },
    mean,
    std,
)

/**
 * [planes] of 0 to 255 values, one after another, each value taken to (value / 255 - mean) / spread by [mean] and
 * [std] in plane order. Every phone model's input is made here, the detectors', the recogniser's, manga-ocr's and
 * LaMa's, so a fix to its rounding reaches them all.
 */
// A mean and spread that leave each value at value / 255, as the bubble detector and LaMa take it
internal val PLAIN_MEAN = floatArrayOf(0f, 0f, 0f)
internal val PLAIN_STD = floatArrayOf(1f, 1f, 1f)

internal fun normalised(planes: List<IntArray>, mean: FloatArray, std: FloatArray): FloatArray {
    val size = planes.first().size
    val out = FloatArray(planes.size * size)
    planes.forEachIndexed { c, plane ->
        for (i in plane.indices) out[c * size + i] = (plane[i] / 255f - mean[c]) / std[c]
    }
    return out
}
