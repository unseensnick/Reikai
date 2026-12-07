package reikai.translate.page.letter

import android.content.res.AssetManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface

/**
 * Measures and draws the lettering in one typeface, by Android's own text engine, so the widths the layout fits to are
 * the widths drawn. Black lettering; a caption on art outlined in white under it. Holds one [Paint], so it is used
 * from one thread at a time.
 */
class LetterPainter(typeface: Typeface) : Measure {

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.typeface = typeface
        color = Color.BLACK
    }
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.typeface = typeface
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
    }

    override fun width(text: String, size: Int): Double {
        fill.textSize = size.toFloat()
        return fill.measureText(text).toDouble()
    }

    /** Draws [lines] onto [page], which must be mutable. */
    fun draw(page: Bitmap, lines: List<LetterLine>) {
        val canvas = Canvas(page)
        for (line in lines) {
            fill.textSize = line.size.toFloat()
            val x = (line.mid - fill.measureText(line.text) / 2).toFloat()
            // A line's place is the top of its box, where the font's ascent starts, as the spike placed it
            val baseline = (line.top - fill.fontMetrics.ascent).toFloat()
            if (line.outline > 0) {
                stroke.textSize = line.size.toFloat()
                // A stroke straddles the glyph's edge, so twice the outline reaches the outline's width outside it
                stroke.strokeWidth = 2f * line.outline
                canvas.drawText(line.text, x, baseline, stroke)
            }
            canvas.drawText(line.text, x, baseline, fill)
        }
    }

    companion object {
        /** Comic Neue Bold (SIL Open Font License, its text beside it in the assets). */
        fun bundled(assets: AssetManager) = LetterPainter(Typeface.createFromAsset(assets, "fonts/comic-neue-bold.ttf"))
    }
}
