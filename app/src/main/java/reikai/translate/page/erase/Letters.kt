package reikai.translate.page.erase

import reikai.translate.page.PageRegion
import reikai.translate.page.image.Box
import reikai.translate.page.image.Components

/**
 * Where a region's lettering goes: [textBox] around its original text in page pixels, [centre] of the text erased,
 * the [bubble] it is in (0 for a caption on art) and, in a joined bubble, its [lobe]. [glyph] is the original's glyph
 * size, which the lettering is sized toward; [ownSize] for a line that keeps its own size (a name plate's line). [from]
 * holds the places, in what the erase was given, of the regions whose English this is.
 */
data class Letter(
    val lettering: String,
    val textBox: Box,
    val centreX: Double,
    val centreY: Double,
    val bubble: Int,
    val lobe: Int,
    val glyph: Double,
    val ownSize: Boolean = false,
    val from: List<Int> = emptyList(),
    val caption: Boolean = false,
)

internal object Letters {

    private const val SAME_ROWS = 1.1

    /** [letters] with one bubble's side-by-side columns joined and a name plate's lines split, as they are lettered. */
    fun arranged(letters: List<Letter>, lines: Components): List<Letter> = split(joined(letters), lines)

    /**
     * The English of [letters] made of one region each that [cramped] names ([Letter.from]), of [regions], where no
     * shorter one is kept.
     */
    fun crampedEnglish(letters: List<Letter>, cramped: List<Int>, regions: List<PageRegion>): List<String> =
        letters.filter { l ->
            l.from.singleOrNull()?.let { it in cramped && !regions[it].keptWords && regions[it].shorter == null } ==
                true
        }.map { it.lettering }

    /** [letters] with each cramped one's English swapped for the shorter one its region keeps, or [shorter] holds. */
    fun shortened(
        letters: List<Letter>,
        cramped: List<Int>,
        regions: List<PageRegion>,
        shorter: Map<String, String>,
    ): List<Letter> = letters.map { l ->
        val region = l.from.singleOrNull()?.takeIf { it in cramped }?.let(regions::get) ?: return@map l
        (region.shorter ?: shorter[l.lettering])?.let { l.copy(lettering = it) } ?: l
    }

    // A model can list one bubble's vertical text as a region per column: side-by-side columns in one lobe become one,
    // read right to left. Stacked lines (a name over an age) stay apart, as do a joined bubble's lobes
    private fun joined(letters: List<Letter>): List<Letter> {
        val groups = mutableListOf<MutableList<Letter>>()
        for (l in letters) {
            val hit = groups.filter { gr -> l.bubble != 0 && gr[0].bubble == l.bubble && gr.any { near(l, it) } }
            hit.drop(1).forEach { gr ->
                hit[0] += gr
                groups.remove(gr)
            }
            if (hit.isNotEmpty()) hit[0] += l else groups += mutableListOf(l)
        }
        return groups.map { gr ->
            if (gr.size == 1) gr[0] else merged(Box.inReadingOrder(gr) { it.textBox }, gr[0].caption)
        }
    }

    /**
     * [parts] lettered as one, their English in the order given over a box round all of them: one bubble's columns, or
     * on the art a caption's lines the read gave apart.
     */
    fun merged(parts: List<Letter>, caption: Boolean): Letter {
        val box = Box.around(parts.map { it.textBox })
        return Letter(
            parts.joinToString(" ") { it.lettering.trim() },
            box,
            (box.left + box.right) / 2.0,
            (box.top + box.bottom) / 2.0,
            parts[0].bubble,
            parts[0].lobe,
            parts.maxOf { it.glyph },
            from = parts.flatMap { it.from },
            caption = caption,
        )
    }

    private fun near(a: Letter, b: Letter): Boolean {
        if (!(a.textBox.isUpright && b.textBox.isUpright) || a.lobe != b.lobe) return false
        val gapX = maxOf(0, maxOf(a.textBox.left, b.textBox.left) - minOf(a.textBox.right, b.textBox.right))
        val overlapY = minOf(a.textBox.bottom, b.textBox.bottom) - maxOf(a.textBox.top, b.textBox.top)
        return gapX <= 0.6 * minOf(a.textBox.width, b.textBox.width) + 8 &&
            overlapY > 0.3 * minOf(a.textBox.height, b.textBox.height)
    }

    // A name plate given as one region of several lines: when its English has as many lines as the detector finds
    // text lines across its box, each line is lettered on its own original line, so the name keeps its size
    private fun split(letters: List<Letter>, lines: Components): List<Letter> = letters.flatMap { l ->
        val parts = l.lettering.lines().map { it.trim() }.filter { it.isNotEmpty() }
        val b = l.textBox
        val rows = lines.parts.map { it.box }.filter {
            it.width > it.height && b.left - 4 <= it.left && it.right <= b.right + 4 &&
                b.top - 4 <= it.top && it.bottom <= b.bottom + 4
        }.sortedBy { it.top }
        // Rows of one size are a bubble's lines (a date over a time), lettered together; a plate's name and age differ
        if (parts.size < 2 || parts.size != rows.size ||
            rows.maxOf { it.height } <= SAME_ROWS * rows.minOf { it.height }
        ) {
            return@flatMap listOf(l)
        }
        parts.zip(rows).map { (text, row) ->
            l.copy(
                lettering = text,
                textBox = Box(row.left - 4, row.top - 4, row.right + 4, row.bottom + 4),
                centreX = row.left + row.width / 2.0,
                centreY = row.top + row.height / 2.0,
                glyph = 1.3 * minOf(row.width, row.height),
                ownSize = true,
            )
        }
    }
}
