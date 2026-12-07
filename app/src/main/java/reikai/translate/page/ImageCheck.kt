package reikai.translate.page

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import java.io.ByteArrayOutputStream

/**
 * Whether a model reads images: it is shown a small picture of a word and a number and asked what it says. A model
 * that cannot see answers something else, which no model list tells apart, LM Studio's least of all.
 */
object ImageCheck {
    const val PROMPT = "What does the text in this image say? Reply with the text only."

    fun passed(answer: String) = answer.contains(NUMBER) && answer.contains(WORD, ignoreCase = true)

    fun image(): ByteArray {
        val bitmap = Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.WHITE)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            textSize = HEIGHT * 0.45f
            typeface = Typeface.DEFAULT_BOLD
            textAlign = Paint.Align.CENTER
        }
        canvas.drawText("$WORD $NUMBER", WIDTH / 2f, HEIGHT * 0.65f, paint)
        val bytes = ByteArrayOutputStream().use { out ->
            bitmap.compress(Bitmap.CompressFormat.JPEG, QUALITY, out)
            out.toByteArray()
        }
        bitmap.recycle()
        return bytes
    }

    private const val WORD = "CAT"
    private const val NUMBER = "47"
    private const val WIDTH = 400
    private const val HEIGHT = 160
    private const val QUALITY = 90
}
