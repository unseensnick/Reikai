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

    override fun numbered(boxes: List<Box>, maxSide: Int, maxPixels: Int): EncodedImage {
        val scale = minOf(1f, maxSide.toFloat() / max(width, height), sqrt(maxPixels.toFloat() / (width * height)))
        val page = bitmapOf(0, 0, width, height)
        val canvas = Canvas(page)
        // Sized for the image sent, so a label reads the same however far the page is scaled
        val outline = Paint().apply {
            style = Paint.Style.STROKE
            strokeWidth = NUMBER_OUTLINE / scale
            color = Color.RED
        }
        val tag = Paint().apply { color = Color.RED }
        val text = Paint().apply {
            color = Color.WHITE
            textSize = NUMBER_SIZE / scale
            isFakeBoldText = true
            isAntiAlias = true
        }
        val gap = NUMBER_GAP / scale
        val pad = NUMBER_PAD / scale
        boxes.forEachIndexed { i, box ->
            canvas.drawRect(box.left - gap, box.top - gap, box.right + gap, box.bottom + gap, outline)
            // Beside the box, left of it unless the page's edge is there, so the label covers none of the box's text
            val label = (i + 1).toString()
            val w = text.measureText(label) + 2 * pad
            val h = text.descent() - text.ascent() + 2 * pad
            val x = if (box.left - gap - w >= 0) box.left - gap - w else box.right + gap
            val y = max(0f, box.top - gap)
            canvas.drawRect(x, y, x + w, y + h, tag)
            canvas.drawText(label, x + pad, y + pad - text.ascent(), text)
        }
        return encode(page, scale)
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

        // In the pixels of the image sent, as the reading on recorded pages was tried
        const val NUMBER_OUTLINE = 2f
        const val NUMBER_SIZE = 20f
        const val NUMBER_GAP = 3f
        const val NUMBER_PAD = 3f
    }
}
