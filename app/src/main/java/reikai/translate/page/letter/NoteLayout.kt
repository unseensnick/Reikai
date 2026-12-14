package reikai.translate.page.letter

import reikai.translate.page.erase.Drawn
import reikai.translate.page.image.Box
import reikai.translate.page.letter.Lettering.Companion.LINE_HEIGHT
import kotlin.math.ceil
import kotlin.math.roundToInt

/** A boxed note of a drawn sign's English: its box on the page and its lines, set inside it. */
data class Note(val box: Box, val lines: List<LetterLine>)

/**
 * Sets the English of lettering left as drawn (a sign, a logo) as small boxed notes, each beside its own original
 * where a reader takes it for that text's: below it, else above, right or left, never across a panel's border, over a
 * bubble or another note or lettering, nor off the page. A note that fits nowhere, or would need more than
 * [MAX_LINES] lines, is left out whole rather than cut, and a page takes at most [MAX_NOTES].
 */
class NoteLayout(private val measure: Measure) {

    /**
     * [drawn]'s notes on a [width] by [height] page: [borders] its panels' borders, [labels] its bubbles, [lettered]
     * the boxes its lettering is set in.
     */
    fun place(
        drawn: List<Drawn>,
        borders: BooleanArray,
        labels: IntArray,
        lettered: List<Box>,
        width: Int,
        height: Int,
    ): List<Note> {
        val page = Box(0, 0, width, height)
        val size = maxOf(MIN_SIZE, (width * SIZE_OF_WIDTH).roundToInt())
        val pad = maxOf(2, size / 3)
        val taken = (lettered + drawn.map { it.box }).toMutableList()
        val notes = mutableListOf<Note>()
        for (d in drawn) {
            if (notes.size == MAX_NOTES) break
            val text = "* " + d.lettering.replace('\n', ' ').trim()
            val rows = wrap(text, size, maxOf(d.box.width.toDouble(), width * MAX_WIDTH_OF_PAGE))
            if (rows.size > MAX_LINES) continue
            val w = ceil(rows.maxOf { measure.width(it, size) }).toInt() + 2 * pad
            val h = ceil(rows.size * size * LINE_HEIGHT).toInt() + 2 * pad
            val gap = maxOf(2, size / 3)
            val cx = (d.box.left + d.box.right) / 2
            val cy = (d.box.top + d.box.bottom) / 2
            val tried = listOf(
                Box(cx - w / 2, d.box.bottom + gap, cx - w / 2 + w, d.box.bottom + gap + h),
                Box(cx - w / 2, d.box.top - gap - h, cx - w / 2 + w, d.box.top - gap),
                Box(d.box.right + gap, cy - h / 2, d.box.right + gap + w, cy - h / 2 + h),
                Box(d.box.left - gap - w, cy - h / 2, d.box.left - gap, cy - h / 2 + h),
            )
            val box = tried.firstOrNull { b ->
                b.left >= 0 && b.top >= 0 && b.right <= width && b.bottom <= height &&
                    taken.none { overlaps(it, b) } && clear(b, borders, labels, width)
            } ?: continue
            taken += box
            notes += Note(
                box.heldTo(page),
                rows.mapIndexed { i, row ->
                    LetterLine(row, (box.left + box.right) / 2.0, box.top + pad + i * size * LINE_HEIGHT, size, false)
                },
            )
        }
        return notes
    }

    // No border pixel and no bubble's paper under the note, so it sits on its own panel's art
    private fun clear(box: Box, borders: BooleanArray, labels: IntArray, width: Int): Boolean {
        for (y in box.top until box.bottom) {
            for (x in box.left until box.right) {
                val p = y * width + x
                if (borders[p] || labels[p] != 0) return false
            }
        }
        return true
    }

    private fun overlaps(a: Box, b: Box) = a.left < b.right && b.left < a.right && a.top < b.bottom && b.top < a.bottom

    private fun wrap(text: String, size: Int, maxWidth: Double): List<String> {
        val rows = mutableListOf<String>()
        var row = ""
        for (word in text.split(' ').filter(String::isNotEmpty)) {
            val next = if (row.isEmpty()) word else "$row $word"
            if (row.isEmpty() || measure.width(next, size) <= maxWidth) {
                row = next
            } else {
                rows += row
                row = word
            }
        }
        if (row.isNotEmpty()) rows += row
        return rows
    }

    companion object {
        const val MAX_NOTES = 3
        const val MAX_LINES = 3
        private const val MIN_SIZE = 14
        private const val SIZE_OF_WIDTH = 0.022
        private const val MAX_WIDTH_OF_PAGE = 0.35
    }
}
