package reikai.translate.page.letter

import reikai.translate.page.erase.Letter
import reikai.translate.page.image.Box
import reikai.translate.page.image.MaskOps
import reikai.translate.page.image.ShapeOps
import kotlin.math.abs
import kotlin.math.ceil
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
 * lines of the same role share one size. The rules and their reasons: `docs/dev/subsystems/manga-page-translation.md`.
 */
class Lettering(private val measure: Measure) {

    /**
     * The lettering for [letters] on a [width] by [height] page whose bubbles [labels] marks, [gray] the filled page's
     * grey levels, which show where open paper runs on past a bubble's shape.
     */
    fun lay(letters: List<Letter>, labels: IntArray, gray: IntArray, width: Int, height: Int): Laid {
        val page = Page(labels, gray, width, height)
        // A blank answer has nothing to letter, and as a plan it would pull a matching plate's size down to the floor
        val plans = letters.indices.mapNotNull { i ->
            if (runs(letters[i].lettering).isEmpty()) null else plan(i, letters, page)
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
        val placed = plans.indices.map { i -> plans[i].letter to place(plans[i], shared[i], typical, letters, page) }
        val lettered = placed.filter { it.second.isNotEmpty() }.map { it.first }
        return Laid(placed.flatMap { it.second }, letters.filter { l -> lettered.none { it === l } })
    }

    /**
     * The [lines] to draw, in drawing order, and the [unlettered] regions: a blank answer, a bubble with no shape left
     * to letter in, or a word wider than the page at the smallest size. Their originals are erased, so the caller
     * decides what they show.
     */
    class Laid(val lines: List<LetterLine>, val unlettered: List<Letter>)

    /** Where one letter may go, and the largest size that fits there. */
    private class Plan(val letter: Letter, val area: Area, val centreY: Double, val oneLine: Boolean, val fit: Int)

    /** The page the lettering goes on. */
    private class Page(val labels: IntArray, val gray: IntArray, val width: Int, val height: Int)

    private fun plan(i: Int, letters: List<Letter>, page: Page): Plan? {
        val l = letters[i]
        val shape = if (l.bubble != 0) splitShape(i, letters, page) ?: return null else null
        var (area, centreY) = if (shape != null) {
            shapeArea(shape, margin(shape) ?: return null, page) ?: return null
        } else {
            captionArea(l.textBox)
        }
        var (one, fit) = fits(l, area, centreY)
        if (shape != null && fit < WIDEN_BELOW * l.glyph) {
            // The bubble's shape is only the text's own column (text on open paper): take the plain paper around it too
            // Keeping the bubble's own margin: open paper has no outline to keep clear of
            shapeArea(withOpenPaper(shape, l.textBox, page), margin(shape)!!, page)?.let { (wider, wideY) ->
                val (wideOne, wideFit) = fits(l, wider, wideY)
                if (wideFit > fit) {
                    area = wider
                    centreY = wideY
                    one = wideOne
                    fit = wideFit
                }
            }
        }
        return Plan(l, area, centreY, one != null, fit)
    }

    /** The one-line size, where a short line written across keeps to one, and the largest size that fits at all. */
    private fun fits(l: Letter, area: Area, centreY: Double): Pair<Int?, Int> {
        val box = l.textBox
        val top = maxOf(MAX_START, l.glyph.toInt())
        // A short line written across (a name, an age) stays on one line unless that makes it tiny
        val one = if (runs(l.lettering).size <= SHORT_WORDS && box.width > box.height) {
            (top downTo ONE_LINE_MIN).firstOrNull { layout(l.lettering, it, area, centreY, 1) != null }
        } else {
            null
        }
        val fit =
            one ?: (top downTo FIT_MIN).firstOrNull { layout(l.lettering, it, area, centreY, null) != null } ?: FIT_MIN
        return one to fit
    }

    private fun place(plan: Plan, fit: Int, typical: Double, letters: List<Letter>, page: Page): List<LetterLine> {
        val l = plan.letter
        val cap = if (plan.oneLine) 1 else null
        // Near the page's typical bubble, never under most of the original's own glyph size
        var limit = maxOf(if (l.bubble != 0) 1.15 * typical else 0.75 * typical, 0.8 * l.glyph)
        if (l.ownSize) limit = 0.8 * l.glyph
        var size = (minOf(fit.toDouble(), limit).toInt() downTo SIZE_MIN)
            .firstOrNull { layout(l.lettering, it, plan.area, plan.centreY, cap) != null } ?: return floor(plan, page)
        var lines = layout(l.lettering, size, plan.area, plan.centreY, cap)!!
        // Smaller while the lines would land on another region's text (a caption across this bubble's edge)
        while (l.bubble != 0 && hits(lines, l, letters) && size > HIT_MIN) {
            layout(l.lettering, size - 1, plan.area, plan.centreY, cap)?.let { lines = it }
            size--
        }
        return lines
    }

    /**
     * English that fits at no size, at the smallest size anyway: the area let out only as far as the words need and
     * the lines centred on it, so most of the lettering stays inside. Rows past the area's ends take its nearest row.
     */
    private fun floor(plan: Plan, page: Page): List<LetterLine> {
        // No line is wider than the area's widest row let out by k each side, so the widest word sets where to start
        val widestWord = words(plan.letter.lettering).maxOf { measure.width(it, SIZE_MIN) }
        val start = ceil(maxOf(0.0, (widestWord - plan.area.widest) / 2)).toInt().let { it + it % 2 }
        for (k in start until page.width step 2) {
            val loose = object : Area {
                override val onArt = plan.area.onArt
                override val widest = plan.area.widest + 2 * k
                override fun across(y: Double): Pair<Double, Double>? {
                    for (dy in 0 until page.height) {
                        val span = plan.area.across(y - dy) ?: plan.area.across(y + dy) ?: continue
                        return (span.first - k) to (span.second + k)
                    }
                    return null
                }
            }
            layout(plan.letter.lettering, SIZE_MIN, loose, plan.centreY, null)?.let { return it }
        }
        return emptyList()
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

        /** The widest span of any row. */
        val widest: Double
        fun across(y: Double): Pair<Double, Double>?
    }

    /**
     * A mask over the page pixels of [win], one pixel past what it holds, so erosion never takes [win]'s edge for the
     * page's.
     */
    private class Shape(val win: Box, val mask: BooleanArray) {
        fun has(x: Int, y: Int) =
            x >= win.left && x < win.right && y >= win.top && y < win.bottom &&
                mask[(y - win.top) * win.width + x - win.left]
    }

    /**
     * The bubble's shape, split with any other region in it: stacked lines straight across, a joined bubble's lobes by
     * nearest text.
     */
    private fun splitShape(i: Int, letters: List<Letter>, page: Page): Shape? {
        val l = letters[i]
        val own = boxOf(page.labels, page.width, page.height) { it == l.bubble } ?: return null
        val win = grow(own, 1, page)
        return Shape(
            win,
            BooleanArray(win.area) { k ->
                val x = win.left + k % win.width
                val y = win.top + k / win.width
                page.labels[y * page.width + x] == l.bubble &&
                    letters.withIndex().all { (j, o) -> j == i || o.bubble != l.bubble || keeps(l, o, x, y) }
            },
        )
    }

    /**
     * [shape] with the paper of its own shade joined to it (4-connected, within 25 grey levels of its median), out to
     * [box]'s longer side around [box]: where a bubble's shape was cut to its text, the paper the text sits on.
     */
    private fun withOpenPaper(shape: Shape, box: Box, page: Page): Shape {
        val r = maxOf(box.width, box.height)
        val near = Box(
            maxOf(0, box.left - r),
            maxOf(0, box.top - r),
            minOf(page.width, box.right + r),
            minOf(page.height, box.bottom + r),
        )
        val shade = ShapeOps.percentile(
            IntArray(shape.mask.count { it }).also { values ->
                var n = 0
                for (k in shape.mask.indices) {
                    if (shape.mask[k]) {
                        val x = shape.win.left + k % shape.win.width
                        values[n++] = page.gray[(shape.win.top + k / shape.win.width) * page.width + x]
                    }
                }
            },
            50.0,
        )
        fun inNear(k: Int) = page.gray[(near.top + k / near.width) * page.width + near.left + k % near.width]
        val paper = MaskOps.components(
            BooleanArray(near.area) { abs(inNear(it) - shade) < SHADE },
            near.width,
            near.height,
            eight = false,
        )
        val joined = (0 until near.area).filter { k ->
            paper.labels[k] != 0 && shape.has(near.left + k % near.width, near.top + k / near.width)
        }.map { paper.labels[it] }.toSet()
        val win = grow(
            Box(
                minOf(shape.win.left, near.left),
                minOf(shape.win.top, near.top),
                maxOf(shape.win.right, near.right),
                maxOf(shape.win.bottom, near.bottom),
            ),
            1,
            page,
        )
        return Shape(
            win,
            BooleanArray(win.area) { k ->
                val x = win.left + k % win.width
                val y = win.top + k / win.width
                val inPaper = x >= near.left && x < near.right && y >= near.top && y < near.bottom &&
                    paper.labels[(y - near.top) * near.width + x - near.left] in joined
                shape.has(x, y) || inPaper
            },
        )
    }

    /** The margin a bubble keeps from its edge: 8% of its shape's smaller side, at least 3 px; null for no shape. */
    private fun margin(shape: Shape): Int? {
        val w = shape.win.width
        var left = Int.MAX_VALUE
        var right = -1
        var top = Int.MAX_VALUE
        var bottom = -1
        for (k in shape.mask.indices) {
            if (!shape.mask[k]) continue
            left = minOf(left, k % w)
            right = maxOf(right, k % w)
            top = minOf(top, k / w)
            bottom = maxOf(bottom, k / w)
        }
        if (right < 0) return null
        return maxOf(3, (0.08 * minOf(right - left, bottom - top)).toInt())
    }

    /** [shape] shrunk from its edge by [steps] px: each row's span, and its middle height. */
    private fun shapeArea(shape: Shape, steps: Int, page: Page): Pair<Area, Double>? {
        val win = shape.win
        val mask = shape.mask
        val eroded = ShapeOps.erode(mask, win.width, win.height, 2 * steps + 1)
        val rows = Array(win.height) { y ->
            val row = y * win.width
            var first = -1
            var last = -1
            for (x in 0 until win.width) {
                if (!eroded[row + x]) continue
                if (first < 0) first = x
                last = x
            }
            if (first < 0) null else (win.left + first).toDouble() to (win.left + last).toDouble()
        }
        val filled = rows.indices.filter { rows[it] != null }
        if (filled.isEmpty()) return null
        val area = object : Area {
            override val onArt = false
            override val widest = filled.maxOf { rows[it]!!.second - rows[it]!!.first }
            override fun across(y: Double): Pair<Double, Double>? {
                val row = y.toInt()
                if (row < 0 || row >= page.height) return null
                return rows.getOrNull(row - win.top)
            }
        }
        return area to (win.top + filled.first() + win.top + filled.last()) / 2.0
    }

    private fun grow(box: Box, by: Int, page: Page) = Box(
        maxOf(0, box.left - by),
        maxOf(0, box.top - by),
        minOf(page.width, box.right + by),
        minOf(page.height, box.bottom + by),
    )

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

    /**
     * A caption on art: its original's box, a tall column taking some of its height as width, a tenth past
     * each end.
     */
    private fun captionArea(box: Box): Pair<Area, Double> {
        val mid = (box.left + box.right) / 2.0
        val half = maxOf(box.width.toDouble(), 0.6 * box.height) / 2
        val from = box.top - 0.1 * box.height
        val to = box.bottom + 0.1 * box.height
        val area = object : Area {
            override val onArt = true
            override val widest = 2 * half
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

        /** A bubble's lettering below this share of the original's glyph size looks for more paper. */
        const val WIDEN_BELOW = 0.6

        /** Grey levels from the shape's median that still count as its paper. */
        const val SHADE = 25.0

        /** Whitespace to Python, not to Kotlin's [Char.isWhitespace]. */
        const val NEXT_LINE = ''

        /** Two regions of the same role (two name plates, two ages): side by side, same kind, much the same box. */
        fun alike(a: Letter, b: Letter): Boolean {
            val x = a.textBox
            val y = b.textBox
            val ha = x.height
            val hb = y.height
            val sideBySide = abs((x.top + x.bottom) - (y.top + y.bottom)) / 2.0 < 0.5 * maxOf(ha, hb)
            // And beside each other: two balloons at one height across the page are not one role
            val near = maxOf(0, maxOf(x.left, y.left) - minOf(x.right, y.right)) <= maxOf(x.width, y.width)
            return sideBySide && near && (a.bubble != 0) == (b.bubble != 0) &&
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

        /** [text] cut at whitespace as Python's `str.split()` cuts it; a regex's class for it is ASCII on the JVM. */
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
