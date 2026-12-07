package reikai.translate.page.letter

import reikai.translate.page.erase.Letter
import reikai.translate.page.image.Box
import reikai.translate.page.image.ShapeOps
import kotlin.math.abs
import kotlin.math.hypot

/** How wide [text] is set in the lettering font at [size] px: the platform's text measure, or a recording in tests. */
fun interface Measure {
    fun width(text: String, size: Int): Double
}

/** One line of lettering: centred on [mid], its line box starting at [top], [outlined] in white on art. */
data class LetterLine(val text: String, val mid: Double, val top: Double, val size: Int, val outlined: Boolean) {
    /** The white outline's width, a little under an eighth of the size, as the spike drew it. */
    val outline: Int get() = if (outlined) maxOf(2, size / 8) else 0
}

/**
 * Lays each region's English out where its original was. In a bubble every line takes the bubble's width at its own
 * height; a caption on art takes its original's box, widened when the original ran down a column. Sizes are tried
 * from large to small until the words fit, then capped near the page's typical bubble so bubbles look alike, and
 * lines of the same role share one size. The rules and their reasons: `docs/dev/plans/translation-rework.md`.
 */
class Lettering(private val measure: Measure) {

    /** The lettering for [letters] on a [width] by [height] page whose bubbles [labels] marks. */
    fun lay(letters: List<Letter>, labels: IntArray, width: Int, height: Int): Laid {
        // A blank answer has nothing to letter, and as a plan it would pull a matching plate's size down to the floor
        val plans = letters.indices.mapNotNull { i ->
            if (runs(letters[i].lettering).isEmpty()) null else plan(i, letters, labels, width, height)
        }
        val shared = plans.map { p -> plans.filter { it === p || alike(p.letter, it.letter) }.minOf { it.fit } }
        val bubbleFits = plans.indices.filter { plans[it].letter.bubble != 0 }.map { shared[it].toDouble() }
        val typical = if (bubbleFits.isEmpty()) {
            0.03 * width / 0.75
        } else {
            ShapeOps.percentile(
                bubbleFits.toDoubleArray(),
                75.0,
            )
        }
        val placed = plans.indices.map { i -> plans[i].letter to place(plans[i], shared[i], typical, letters) }
        val lettered = placed.filter { it.second.isNotEmpty() }.map { it.first }
        return Laid(placed.flatMap { it.second }, letters.filter { l -> lettered.none { it === l } })
    }

    /**
     * The [lines] to draw, in drawing order, and the [unlettered] regions: a blank answer, a bubble with no shape left
     * to letter in, or English that fits at no size. Their originals are erased, so the caller decides what they show.
     */
    class Laid(val lines: List<LetterLine>, val unlettered: List<Letter>)

    /** Where one letter may go, and the largest size that fits there. */
    private class Plan(val letter: Letter, val area: Area, val centreY: Double, val oneLine: Boolean, val fit: Int)

    private fun plan(i: Int, letters: List<Letter>, labels: IntArray, width: Int, height: Int): Plan? {
        val l = letters[i]
        val box = l.textBox
        val (area, centreY) = if (l.bubble != 0) {
            bubbleArea(i, letters, labels, width, height) ?: return null
        } else {
            captionArea(box)
        }
        val top = maxOf(MAX_START, l.glyph.toInt())
        val words = runs(l.lettering).size
        // A short line written across (a name, an age) stays on one line unless that makes it tiny
        val one = if (words <= SHORT_WORDS && box.width > box.height) {
            (top downTo ONE_LINE_MIN).firstOrNull { layout(l.lettering, it, area, centreY, 1) != null }
        } else {
            null
        }
        val fit =
            one ?: (top downTo FIT_MIN).firstOrNull { layout(l.lettering, it, area, centreY, null) != null } ?: FIT_MIN
        return Plan(l, area, centreY, one != null, fit)
    }

    private fun place(plan: Plan, fit: Int, typical: Double, letters: List<Letter>): List<LetterLine> {
        val l = plan.letter
        val cap = if (plan.oneLine) 1 else null
        // Near the page's typical bubble, never under most of the original's own glyph size
        var limit = maxOf(if (l.bubble != 0) 1.15 * typical else 0.75 * typical, 0.8 * l.glyph)
        if (l.ownSize) limit = 0.8 * l.glyph
        var size = (minOf(fit.toDouble(), limit).toInt() downTo SIZE_MIN)
            .firstOrNull { layout(l.lettering, it, plan.area, plan.centreY, cap) != null } ?: return emptyList()
        var lines = layout(l.lettering, size, plan.area, plan.centreY, cap)!!
        // Smaller while the lines would land on another region's text (a caption across this bubble's edge)
        while (l.bubble != 0 && hits(lines, l, letters) && size > HIT_MIN) {
            layout(l.lettering, size - 1, plan.area, plan.centreY, cap)?.let { lines = it }
            size--
        }
        return lines
    }

    /** The lines [text] takes at [size] centred on [centreY], or null where it does not fit in [maxLines] or fewer. */
    private fun layout(text: String, size: Int, area: Area, centreY: Double, maxLines: Int?): List<LetterLine>? {
        val lineHeight = size * LINE_HEIGHT
        val words = words(text)
        for (n in 1..minOf(words.size, maxLines ?: words.size)) {
            val top = centreY - n * lineHeight / 2
            val lines = mutableListOf<LetterLine>()
            var i = 0
            for (k in 0 until n) {
                val lo = area.across(top + k * lineHeight) ?: break
                val hi = area.across(top + (k + 1) * lineHeight) ?: break
                val left = maxOf(lo.first, hi.first)
                val right = minOf(lo.second, hi.second)
                val line = mutableListOf<String>()
                while (i < words.size && measure.width(join(line + words[i]), size) <= right - left) line += words[i++]
                if (line.isEmpty()) break
                lines += LetterLine(join(line), (left + right) / 2, top + k * lineHeight, size, area.onArt)
            }
            if (i == words.size && lines.size == n) return lines
        }
        return null
    }

    private fun hits(lines: List<LetterLine>, l: Letter, letters: List<Letter>): Boolean = lines.any { line ->
        val w = measure.width(line.text, line.size)
        val left = line.mid - w / 2
        val right = line.mid + w / 2
        val bottom = line.top + line.size * LINE_HEIGHT
        letters.any { o ->
            val b = o.textBox
            o !== l && o.bubble != l.bubble &&
                left < b.right + HIT_MARGIN && right > b.left - HIT_MARGIN &&
                line.top < b.bottom + HIT_MARGIN && bottom > b.top - HIT_MARGIN
        }
    }

    /** The span free for a line at a height, null where there is none: a bubble's eroded shape, or a caption's box. */
    private interface Area {
        val onArt: Boolean
        fun across(y: Double): Pair<Double, Double>?
    }

    /**
     * The bubble's shape, split with any other region in it (stacked lines straight across, a joined bubble's lobes by
     * nearest text), then shrunk from its outline by 8% of its smaller side, at least 3 px; and the shape's middle height.
     */
    private fun bubbleArea(
        i: Int,
        letters: List<Letter>,
        labels: IntArray,
        width: Int,
        height: Int,
    ): Pair<Area, Double>? {
        val l = letters[i]
        val own = boxOf(labels, width, height) { it == l.bubble } ?: return null
        // One pixel past the bubble, so a cut window's edge is not taken for the page's, which erosion counts as set
        val win = Box(
            maxOf(0, own.left - 1),
            maxOf(0, own.top - 1),
            minOf(width, own.right + 1),
            minOf(
                height,
                own.bottom + 1,
            ),
        )
        val mask = BooleanArray(win.area) { k ->
            val x = win.left + k % win.width
            val y = win.top + k / win.width
            labels[y * width + x] == l.bubble &&
                letters.withIndex().all { (j, o) -> j == i || o.bubble != l.bubble || keeps(l, o, x, y) }
        }
        val xs = mask.indices.filter { mask[it] }.map { it % win.width }
        val ys = mask.indices.filter { mask[it] }.map { it / win.width }
        if (xs.isEmpty()) return null
        val steps = maxOf(3, (0.08 * minOf(xs.max() - xs.min(), ys.max() - ys.min())).toInt())
        val shape = ShapeOps.erode(mask, win.width, win.height, 2 * steps + 1)
        val rows = Array(win.height) { y ->
            val set = (0 until win.width).filter { shape[y * win.width + it] }
            if (set.isEmpty()) null else (win.left + set.first()).toDouble() to (win.left + set.last()).toDouble()
        }
        val filled = rows.indices.filter { rows[it] != null }
        if (filled.isEmpty()) return null
        val area = object : Area {
            override val onArt = false
            override fun across(y: Double): Pair<Double, Double>? {
                val row = y.toInt()
                if (row < 0 || row >= height) return null
                return rows.getOrNull(row - win.top)
            }
        }
        return area to (win.top + filled.first() + win.top + filled.last()) / 2.0
    }

    /** Whether [l] keeps the pixel at [x], [y] of a bubble it shares with [o]. */
    private fun keeps(l: Letter, o: Letter, x: Int, y: Int): Boolean {
        val a = l.textBox
        val b = o.textBox
        if (minOf(a.right, b.right) - maxOf(a.left, b.left) > 0.5 * minOf(a.width, b.width)) {
            // Stacked lines (a name over an age): cut straight across between them, each keeps the full width
            val cut = (minOf(a.bottom, b.bottom) + maxOf(a.top, b.top)) / 2.0
            return if (a.top < b.top) y < cut else y >= cut
        }
        return hypot(x - l.centreX, y - l.centreY) <= hypot(x - o.centreX, y - o.centreY)
    }

    /** A caption on art: its original's box, a tall column taking some of its height as width, a tenth over each end. */
    private fun captionArea(box: Box): Pair<Area, Double> {
        val mid = (box.left + box.right) / 2.0
        val half = maxOf(box.width.toDouble(), 0.6 * box.height) / 2
        val from = box.top - 0.1 * box.height
        val to = box.bottom + 0.1 * box.height
        val area = object : Area {
            override val onArt = true
            override fun across(y: Double) = if (y in from..to) (mid - half) to (mid + half) else null
        }
        return area to (box.top + box.bottom) / 2.0
    }

    private fun boxOf(labels: IntArray, width: Int, height: Int, pick: (Int) -> Boolean): Box? {
        var left = width
        var top = height
        var right = -1
        var bottom = -1
        for (p in labels.indices) {
            if (!pick(labels[p])) continue
            left = minOf(left, p % width)
            right = maxOf(right, p % width)
            top = minOf(top, p / width)
            bottom = maxOf(bottom, p / width)
        }
        return if (right < 0) null else Box(left, top, right + 1, bottom + 1)
    }

    private companion object {
        const val LINE_HEIGHT = 1.12
        const val MAX_START = 44
        const val SHORT_WORDS = 3
        const val ONE_LINE_MIN = 12
        const val FIT_MIN = 10
        const val SIZE_MIN = 8
        const val HIT_MIN = 10
        const val HIT_MARGIN = 6

        /** Whitespace to Python, not to Kotlin's [Char.isWhitespace]. */
        const val NEXT_LINE = ''

        /** Two regions of the same role (two name plates, two ages): side by side, same kind, much the same box. */
        fun alike(a: Letter, b: Letter): Boolean {
            val x = a.textBox
            val y = b.textBox
            val ha = x.height
            val hb = y.height
            val sideBySide = abs((x.top + x.bottom) - (y.top + y.bottom)) / 2.0 < 0.5 * maxOf(ha, hb)
            return sideBySide && (a.bubble != 0) == (b.bubble != 0) &&
                abs(ha - hb) <= 0.2 * maxOf(ha, hb) && abs(x.width - y.width) <= 0.3 * maxOf(x.width, y.width)
        }

        /** Words, a long hyphenated one breakable after each hyphen with more after it. */
        fun words(text: String): List<String> {
            val out = mutableListOf<String>()
            for (run in runs(text)) {
                var start = 0
                for (i in 1 until run.length - 1) {
                    if (run[i] == '-' && i > start) {
                        out += run.substring(start, i + 1)
                        start = i + 1
                    }
                }
                out += run.substring(start)
            }
            return out
        }

        /** [text] cut at whitespace as Python's `str.split()` cuts it, since a regex's whitespace class is ASCII on the JVM. */
        fun runs(text: String): List<String> {
            val out = mutableListOf<String>()
            val run = StringBuilder()
            for (c in text) {
                if (!c.isWhitespace() && c != NEXT_LINE) {
                    run.append(c)
                } else if (run.isNotEmpty()) {
                    out += run.toString()
                    run.clear()
                }
            }
            if (run.isNotEmpty()) out += run.toString()
            return out
        }

        /** A piece ending in a hyphen joins the next without a space. */
        fun join(words: List<String>) =
            words.withIndex().joinToString("") { (i, w) ->
                w + if (w.endsWith("-") ||
                    i == words.lastIndex
                ) {
                    ""
                } else {
                    " "
                }
            }
    }
}
