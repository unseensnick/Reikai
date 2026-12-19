package reikai.translate.page.letter

import reikai.translate.page.erase.Drawn
import reikai.translate.page.image.Box
import reikai.translate.page.image.TextAxis
import reikai.translate.page.letter.Lettering.Companion.LINE_HEIGHT
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * A drawn sign's English: its [lines], set in [style] and turned [angle] degrees about ([midX], [midY]) when it runs
 * along a column, and [box], what it covers on the page.
 */
data class Note(
    val box: Box,
    val lines: List<LetterLine>,
    val style: DrawnStyle = DrawnStyle.PLAIN,
    val angle: Double = 0.0,
    val midX: Double = 0.0,
    val midY: Double = 0.0,
)

/**
 * Sets the English of lettering left as drawn (a sign, a logo, a move's name) beside its own original, as a scanlator
 * would: along a column the original runs down, on its right, else its left, in one line no longer than [ALONG] times
 * the column; otherwise below it, else above, right or left. Never across a panel's border, over a bubble or another
 * note or lettering, nor off the page. A note that fits nowhere, or would need more than [MAX_LINES] lines, is left out
 * whole rather than cut, and a page takes at most [MAX_NOTES].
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
        // A sign's own box, upright round a slanted column, takes in the art beside it: its ink is what its note keeps off
        val ink = BooleanArray(width * height).also { mask -> drawn.forEach { d -> d.ink.forEach { mask[it] = true } } }
        val notes = mutableListOf<Note>()
        for (d in drawn) {
            if (notes.size == MAX_NOTES) break
            val text = d.lettering.replace('\n', ' ').trim()
            val axis = TextAxis.of(d.ink, width)
            val ground = Ground(
                borders,
                labels,
                ink,
                lettered + drawn.filter { it !== d }.map { it.box } + notes.map { it.box },
            )
            val note = axis?.takeIf { it.down }?.let { along(text, d.style, it, size, ground, page) }
                ?: across(text, d, size, ground, width, height)
                ?: continue
            notes += note
        }
        return notes
    }

    // One line along the column, the largest size up to the column's detected thickness (thinner than its brushed
    // glyphs; stepped down a tenth at a time, from no more than [MAX_SCALE] times the page's note size) that fits beside
    // it, right side first
    private fun along(
        text: String,
        style: DrawnStyle,
        axis: TextAxis,
        base: Int,
        ground: Ground,
        page: Box,
    ): Note? {
        val rad = Math.toRadians(axis.angle)
        val ux = cos(rad)
        val uy = sin(rad)
        // The perpendicular pointing right on the page, then left
        val sides = listOf(uy to -ux, -uy to ux).sortedByDescending { it.first }
        val start = minOf(maxOf(base, axis.thickness.toInt()), base * MAX_SCALE)
        for (size in generateSequence(start) { (it * STEP).toInt().takeIf { s -> s >= MIN_SIZE } }) {
            val length = measure.width(text, size)
            if (length > axis.length * ALONG) continue
            val thick = size * LINE_HEIGHT
            val gap = maxOf(2, size / 3)
            val glow = GLOW * maxOf(2, size / 8)
            for ((nx, ny) in sides) {
                val halfT = size * HALF_HEIGHT + glow
                val reach = axis.thickness / 2 + gap + halfT
                val cx = axis.midX + nx * reach
                val cy = axis.midY + ny * reach
                val halfL = length / 2 + glow
                val corners = listOf(-1.0 to -1.0, -1.0 to 1.0, 1.0 to -1.0, 1.0 to 1.0).map { (a, b) ->
                    cx + ux * halfL * a + nx * halfT * b to cy + uy * halfL * a + ny * halfT * b
                }
                val box = Box(
                    floor(corners.minOf { it.first }).toInt(),
                    floor(corners.minOf { it.second }).toInt(),
                    ceil(corners.maxOf { it.first }).toInt() + 1,
                    ceil(corners.maxOf { it.second }).toInt() + 1,
                )
                if (box.left < 0 || box.top < 0 || box.right > page.right || box.bottom > page.bottom) continue
                val inside = { x: Int, y: Int ->
                    val dx = x + 0.5 - cx
                    val dy = y + 0.5 - cy
                    abs(dx * ux + dy * uy) <= halfL && abs(dx * nx + dy * ny) <= halfT
                }
                if (!ground.clear(box, page.right, inside)) continue
                return Note(
                    box,
                    listOf(LetterLine(text, cx, cy - thick / 2, size, outlined = true)),
                    style,
                    axis.angle,
                    cx,
                    cy,
                )
            }
        }
        return null
    }

    // Upright lines below the original, else above, right or left, as a note was set before it ran along columns
    private fun across(
        text: String,
        d: Drawn,
        size: Int,
        ground: Ground,
        width: Int,
        height: Int,
    ): Note? {
        val rows = wrap(text, size, maxOf(d.box.width.toDouble(), width * MAX_WIDTH_OF_PAGE))
        if (rows.isEmpty() || rows.size > MAX_LINES) return null
        // The glow's reach, and room for the glyphs past their line's band, top and bottom
        val glow = GLOW * maxOf(2, size / 8)
        val pad = glow + ceil(size * (HALF_HEIGHT - LINE_HEIGHT / 2)).toInt()
        val w = ceil(rows.maxOf { measure.width(it, size) }).toInt() + 2 * glow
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
                ground.taken.none { it.overlaps(b) } && ground.clear(b, width) { _, _ -> true }
        } ?: return null
        return Note(
            box,
            rows.mapIndexed { i, row ->
                LetterLine(row, (box.left + box.right) / 2.0, box.top + pad + i * size * LINE_HEIGHT, size, true)
            },
            d.style,
        )
    }

    // What a note keeps off: panel borders, bubbles' paper, drawn lettering's ink and the boxes already taken
    private class Ground(
        val borders: BooleanArray,
        val labels: IntArray,
        val ink: BooleanArray,
        val taken: List<Box>,
    ) {
        /** Whether none of it lies under [box]'s pixels that are [inside] the note, on a page [width] wide. */
        fun clear(box: Box, width: Int, inside: (Int, Int) -> Boolean): Boolean {
            val near = taken.filter { it.overlaps(box) }
            for (y in box.top until box.bottom) {
                for (x in box.left until box.right) {
                    if (!inside(x, y)) continue
                    val p = y * width + x
                    if (borders[p] || labels[p] != 0 || ink[p] || near.any { it.holds(x, y) }) return false
                }
            }
            return true
        }
    }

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

        /** How far a note along a column may run past the column's own length. */
        const val ALONG = 1.5
        private const val MIN_SIZE = 14

        // A note's glyphs reach this far, in its size, either side of their line's middle (a brush face's descenders
        // past the line's band), and its glow this many outlines past them; [LetterPainter.drawNotes] draws to these
        const val HALF_HEIGHT = 0.75
        const val GLOW = 3
        private const val MAX_SCALE = 3
        private const val STEP = 0.9
        private const val SIZE_OF_WIDTH = 0.022
        private const val MAX_WIDTH_OF_PAGE = 0.35
    }
}
