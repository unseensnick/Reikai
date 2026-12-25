package reikai.translate.page.letter

import android.content.res.AssetManager
import android.graphics.Bitmap
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface

/**
 * Measures and draws the lettering in one typeface, by Android's own text engine, so the widths the layout fits to are
 * the widths drawn. Black lettering, a caption on art outlined in white under it; on a dark ground white, outlined in
 * black. Holds its [Paint]s, so it is used from one thread at a time.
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

    private val glow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.typeface = typeface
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
            fill.color = if (line.light) Color.WHITE else Color.BLACK
            stroke.color = if (line.light) Color.BLACK else Color.WHITE
            if (line.outline > 0) {
                stroke.textSize = line.size.toFloat()
                // A stroke straddles the glyph's edge, so twice the outline reaches the outline's width outside it
                stroke.strokeWidth = 2f * line.outline
                canvas.drawText(line.text, x, baseline, stroke)
            }
            canvas.drawText(line.text, x, baseline, fill)
        }
    }

    /**
     * Draws [notes] onto [page], in their own colours with no box: a soft glow, a rim, then the glyphs, each note turned
     * about its middle when it runs along a column.
     */
    fun drawNotes(page: Bitmap, notes: List<Note>) {
        val canvas = Canvas(page)
        for (note in notes) {
            canvas.save()
            if (note.angle != 0.0) canvas.rotate(note.angle.toFloat(), note.midX.toFloat(), note.midY.toFloat())
            for (line in note.lines) {
                fill.textSize = line.size.toFloat()
                stroke.textSize = line.size.toFloat()
                glow.textSize = line.size.toFloat()
                val x = (line.mid - fill.measureText(line.text) / 2).toFloat()
                // The glyphs centred on the line's band, as the layout reserved round it ([NoteLayout.HALF_HEIGHT])
                val metrics = fill.fontMetrics
                val baseline = (
                    line.top + line.size * Lettering.LINE_HEIGHT / 2 -
                        (metrics.ascent + metrics.descent) / 2
                    )
                    .toFloat()
                // Its stroke and its blur each reach half the glow [NoteLayout.GLOW] keeps room for
                val reach = NoteLayout.GLOW * line.outline / 2f
                glow.color = OPAQUE or note.style.glow
                glow.strokeWidth = 2f * reach
                // A blur's mask filter draws on a software canvas, which a bitmap's is
                glow.maskFilter = BlurMaskFilter(reach, BlurMaskFilter.Blur.NORMAL)
                canvas.drawText(line.text, x, baseline, glow)
                stroke.color = OPAQUE or note.style.rim
                stroke.strokeWidth = 2f * line.outline
                canvas.drawText(line.text, x, baseline, stroke)
                fill.color = OPAQUE or note.style.fill
                canvas.drawText(line.text, x, baseline, fill)
            }
            canvas.restore()
        }
    }

    companion object {
        /** Comic Neue Bold (SIL Open Font License, its text beside it in the assets). */
        fun bundled(assets: AssetManager) = LetterPainter(Typeface.createFromAsset(assets, "fonts/comic-neue-bold.ttf"))

        /** Kaushan Script, a brush face for drawn lettering's English (SIL Open Font License, its text beside it). */
        fun bundledDrawn(assets: AssetManager) =
            LetterPainter(Typeface.createFromAsset(assets, "fonts/kaushan-script-regular.ttf"))

        private const val OPAQUE = 0xFF shl 24
    }
}
