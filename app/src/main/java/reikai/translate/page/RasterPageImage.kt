package reikai.translate.page

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import reikai.translate.page.image.Box
import reikai.translate.page.image.Raster
import java.io.ByteArrayOutputStream
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** A decoded page as an engine that reads images sees it, encoded as JPEG when asked for, whole or a part. */
internal class RasterPageImage(private val raster: Raster) : PageImage {
    override val width get() = raster.width
    override val height get() = raster.height

    override fun whole(maxSide: Int, maxPixels: Int): EncodedImage {
        val scale = minOf(1f, maxSide.toFloat() / max(width, height), sqrt(maxPixels.toFloat() / (width * height)))
        return encode(bitmapOf(0, 0, width, height), scale)
    }

    override fun part(left: Int, top: Int, right: Int, bottom: Int, longSide: Int, outlines: List<Box>): EncodedImage {
        val part = bitmapOf(left, top, right, bottom)
        if (outlines.isNotEmpty()) {
            val canvas = Canvas(part)
            outlines.forEachIndexed { at, box ->
                val paint = Paint().apply {
                    style = Paint.Style.STROKE
                    strokeWidth = OUTLINE
                    color = if (at == 0) Color.RED else Color.BLUE
                }
                canvas.drawRect(
                    (box.left - left).toFloat(),
                    (box.top - top).toFloat(),
                    (box.right - left).toFloat(),
                    (box.bottom - top).toFloat(),
                    paint,
                )
            }
        }
        return encode(part, longSide.toFloat() / max(part.width, part.height))
    }

    // One mutable copy, which the outlines are drawn on
    private fun bitmapOf(left: Int, top: Int, right: Int, bottom: Int): Bitmap =
        Bitmap.createBitmap(right - left, bottom - top, Bitmap.Config.ARGB_8888).apply {
            setPixels(raster.argb, top * raster.width + left, raster.width, 0, 0, right - left, bottom - top)
        }

    private fun encode(bitmap: Bitmap, scale: Float): EncodedImage {
        val sent = if (scale == 1f) {
            bitmap
        } else {
            Bitmap.createScaledBitmap(
                bitmap,
                max(1, (bitmap.width * scale).roundToInt()),
                max(1, (bitmap.height * scale).roundToInt()),
                true,
            )
        }
        val bytes = ByteArrayOutputStream().use { out ->
            sent.compress(Bitmap.CompressFormat.JPEG, QUALITY, out)
            out.toByteArray()
        }
        val image = EncodedImage(bytes, sent.width, sent.height)
        if (sent !== bitmap) sent.recycle()
        bitmap.recycle()
        return image
    }

    private companion object {
        const val QUALITY = 92

        // As thick as the spike drew them, at the page's own resolution
        const val OUTLINE = 3f
    }
}
