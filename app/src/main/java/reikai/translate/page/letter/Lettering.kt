package reikai.translate.page.letter

import reikai.translate.page.erase.Letter
import reikai.translate.page.erase.Letters
import reikai.translate.page.image.Box
import reikai.translate.page.image.Mask
import reikai.translate.page.image.MaskOps
import reikai.translate.page.image.ShapeOps
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.hypot

/** How wide [text] is set in the lettering font at [size] px: the platform's text measure, or a recording in tests. */
fun interface Measure {
    fun width(text: String, size: Int): Double
}

/**
 * One line of lettering: centred on [mid], its line box starting at [top], [outlined] in white on art. A [light] line
 * goes on a dark ground, white outlined in black.
 */
data class LetterLine(
    val text: String,
    val mid: Double,
    val top: Double,
    val size: Int,
    val outlined: Boolean,
    val light: Boolean = false,
    /** Set in the caption font, which the lettering font stands for until one is picked. */
    val caption: Boolean = false,
) {
    /** The outline's width, a little under an eighth of the size, as the spike drew it. */
    val outline: Int get() = if (outlined || light) outlineAt(size) else 0

    companion object {
        /** The outline's width on a line of [size]. */
        fun outlineAt(size: Int) = maxOf(2, size / 8)
    }
}

/**
 * Lays each region's English out where its original was. In a bubble every line takes the bubble's width at its own
 * height; a caption on art takes its original's box, widened when the original ran down a column, and the art around
 * it when the words fit there at no readable size. Sizes are tried from large to small until the words fit, then
 * capped near the page's typical bubble so bubbles look alike, and lines of the same role share one size. The rules
 * and their reasons: `docs/dev/subsystems/manga-page-translation.md`.
 */
class Lettering(private val measure: Measure, private val captionMeasure: Measure = measure) {

    /**
     * The lettering for [letters] on a [width] by [height] page whose bubbles [labels] marks, with the [drawings] the
     * erase kept in them, [gray] the filled page's grey levels, which show where open paper runs on past a bubble's shape.
     */
    fun lay(
        letters: List<Letter>,
        labels: IntArray,
        drawings: BooleanArray,
        gray: IntArray,
        width: Int,
        height: Int,
    ): List<LetterLine> = laid(letters, labels, drawings, gray, width, height).lines

    /**
     * [lay]'s lines, and the regions ([Letter.from]) whose own English letters under [CRAMPED] of the page's width and
     * [ROOM] of the size it is capped at, which a shorter English could letter larger. A letter joined from several
     * regions, a name plate's line, or a line of [SHORT_WORDS] words or fewer is never one: the first two are not one
     * region's answer, and the last has nothing to cut, small for its box rather than for its length.
     */
    fun laid(
        letters: List<Letter>,
        labels: IntArray,
        drawings: BooleanArray,
        gray: IntArray,
        width: Int,
        height: Int,
    ): Laid {
        val page = Page(labels, drawings, gray, width, height)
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
        val placed = plans.indices.map { i -> onPage(place(plans[i], shared[i], typical, letters, page), page) }
        // Two regions on the art laid onto each other are one caption's lines the read gave apart: lettered as one
        collision(plans.map { it.letter }, placed)?.let { (a, b) ->
            val one = Letters.merged(inReadingOrder(a, b), a.caption || b.caption)
            return laid(letters.filter { it !== a && it !== b } + one, labels, drawings, gray, width, height)
        }
        // Under a readable size, and under half the size this letter is capped at, past which no shorter English letters
        val cramped = plans.indices.filter { i ->
            val l = plans[i].letter
            val floor = minOf(CRAMPED * width, ROOM * limit(l, typical))
            fun under(lines: List<LetterLine>) = (lines.minOfOrNull { it.size } ?: SIZE_MIN) < floor
            // Small only for sharing an alike neighbour's size is that neighbour's to shorten, not this one's
            l.from.size == 1 && !l.ownSize && words(l.lettering).size > SHORT_WORDS && under(placed[i]) &&
                (shared[i] == plans[i].fit || under(place(plans[i], plans[i].fit, typical, letters, page)))
        }
        return Laid(placed.flatMap { onGround(it, page) }, cramped.map { plans[it].letter.from.single() })
    }

    class Laid(val lines: List<LetterLine>, val cramped: List<Int>)

    // The first two letters on the art alike enough to be one caption's parts whose laid lines land on each other; any
    // other two that collide are left as they are, as a sound effect and a caption joined would read as one sentence
    private fun collision(letters: List<Letter>, placed: List<List<LetterLine>>): Pair<Letter, Letter>? {
        fun box(line: LetterLine): Box {
            val half = width(line) / 2
            return Box(
                (line.mid - half).toInt(),
                line.top.toInt(),
                (line.mid + half).toInt(),
                (line.top + line.size * LINE_HEIGHT).toInt(),
            )
        }
        val art = letters.indices.filter { letters[it].bubble == 0 && placed[it].isNotEmpty() }
        for (i in art) {
            for (j in art) {
                if (j <= i) continue
                if (!oneCaption(letters[i], letters[j])) continue
                val hit = placed[i].any { a -> placed[j].any { b -> box(a).overlaps(box(b)) } }
                if (hit) return letters[i] to letters[j]
            }
        }
        return null
    }

    // A caption's lines top first; its columns, as a bubble's, right to left, by the one reading order every stage takes
    private fun inReadingOrder(a: Letter, b: Letter) = Box.inReadingOrder(listOf(a, b)) { it.textBox }

    // Of one size and neither a name plate's own row, which the plate keeps apart on purpose
    private fun oneCaption(a: Letter, b: Letter) = !a.ownSize && !b.ownSize &&
        maxOf(a.glyph, b.glyph) <= SAME_GLYPH * minOf(a.glyph, b.glyph)

    /**
     * A region's [lines], all [LetterLine.light] when the filled ground under them is dark: the median grey of their
     * boxes under [DARK_GROUND] (narration on black). Black lettering there read as a white blot.
     */
    private fun onGround(lines: List<LetterLine>, page: Page): List<LetterLine> {
        val under = lines.flatMap { line ->
            val half = width(line) / 2
            val x0 = maxOf(0, (line.mid - half).toInt())
            val x1 = minOf(page.width, (line.mid + half).toInt() + 1)
            val y0 = maxOf(0, line.top.toInt())
            val y1 = minOf(page.height, (line.top + line.size * LINE_HEIGHT).toInt() + 1)
            (y0 until y1).flatMap { y -> (x0 until x1).map { x -> page.gray[y * page.width + x] } }
        }.sorted()
        val dark = under.isNotEmpty() && under[under.size / 2] < DARK_GROUND
        return if (dark) lines.map { it.copy(light = true) } else lines
    }

    // A caption's area, and one let out for a word too long for it, can run past the page's edge: the lines move in
    // together by what the furthest runs over
    private fun onPage(lines: List<LetterLine>, page: Page): List<LetterLine> {
        if (lines.isEmpty()) return lines
        fun over(from: Double, to: Double, end: Int) = if (from < 0) from else maxOf(0.0, minOf(from, to - end))
        val dx = over(lines.minOf { it.mid - width(it) / 2 }, lines.maxOf { it.mid + width(it) / 2 }, page.width)
        val dy = over(lines.minOf { it.top }, lines.maxOf { it.top + it.size * LINE_HEIGHT }, page.height)
        return if (dx == 0.0 && dy == 0.0) lines else lines.map { it.copy(mid = it.mid - dx, top = it.top - dy) }
    }

    /** Where one letter may go, and the largest size that fits there. */
    private class Plan(val letter: Letter, val area: Area, val centreY: Double, val oneLine: Boolean, val fit: Int)

    /** The page the lettering goes on. */
    private class Page(
        val labels: IntArray,
        val drawings: BooleanArray,
        val gray: IntArray,
        val width: Int,
        val height: Int,
    ) {
        val bounds = Box(0, 0, width, height)

        // Each bubble's box, found in one pass rather than one a letter
        private val boxes: List<Box?> by lazy {
            val count = (labels.maxOrNull() ?: 0) + 1
            val left = IntArray(count) { width }
            val top = IntArray(count) { height }
            val right = IntArray(count)
            val bottom = IntArray(count)
            for (p in labels.indices) {
                val label = labels[p]
                val x = p % width
                val y = p / width
                left[label] = minOf(left[label], x)
                top[label] = minOf(top[label], y)
                right[label] = maxOf(right[label], x + 1)
                bottom[label] = maxOf(bottom[label], y + 1)
            }
            List(count) { if (right[it] == 0) null else Box(left[it], top[it], right[it], bottom[it]) }
        }

        /** [bubble]'s box, or null for a label on no pixel. */
        fun boxOf(bubble: Int): Box? = boxes.getOrNull(bubble)
    }

    private fun plan(i: Int, letters: List<Letter>, page: Page): Plan {
        val l = letters[i]
        val cut = if (l.bubble != 0) splitShape(i, letters, page) else null
        val inside = cut?.let { s -> margin(s)?.let { shapeArea(s, it, page, l.centreX) } }
        // Its original is erased, so a bubble with no room inside its margin is lettered on its own box, as a caption is
        val shape = cut.takeIf { inside != null }
        var (area, centreY) = inside ?: captionArea(l.textBox)
        var (one, fit) = fits(l, area, centreY)
        // A drawing kept in the bubble, or a joined neighbour's strip, can narrow its middle: lettering there under most
        // of the original's size, or opening on a lone word over a far wider line, goes where it letters best
        val starved = (fit ?: FIT_MIN) < OWN_SHARE * l.glyph
        if (shape != null && one == null &&
            (starved || fit?.let { strands(layout(l, it, area, centreY, null)) } == true)
        ) {
            placed(l, area, centreY, fit, starved)?.let { (y, f) ->
                centreY = y
                fit = f
            }
        }
        val small = (fit ?: FIT_MIN) < WIDEN_BELOW * l.glyph
        val wider = when {
            // A caption that fits at no size from FIT_MIN up in its own box, or letters under most of its original's
            // size there (a big sound effect in a small box), takes the art around it, as a bubble takes open paper
            shape == null -> if (fit == null || small) widerCaptionArea(l, letters, page) else null
            // A name plate's line keeps to its own row of the plate, which is why it was split from the others
            l.ownSize -> null
            // The bubble's shape is only the text's own column (text on open paper): take the plain paper around it too
            // Keeping the bubble's own margin: open paper has no outline to keep clear of
            small -> shapeArea(
                withOpenPaper(shape, l.textBox, page),
                margin(shape)!!,
                page,
                l.centreX,
            )
            else -> null
        }
        wider?.let { (around, wideY) ->
            // Widened only for size, a caption letters at most half its original's height and no wider than its box
            // and a glyph each side, so the art it covers is about what its own lettering covered; unbounded, sound
            // effects grew to three times their box's size, or ran out in one long line
            val forSize = shape == null && fit != null
            val wideArea = if (forSize) across(around, l.textBox.left - l.glyph, l.textBox.right + l.glyph) else around
            val (wideOne, fitThere) = fits(l, wideArea, wideY)
            val wideFit = if (forSize) fitThere?.let { minOf(it, (ART_SHARE * l.glyph).toInt()) } else fitThere
            if ((wideFit ?: FIT_MIN) > (fit ?: FIT_MIN)) {
                area = wideArea
                // The free rows' middle can sit well off the original (a split caption's row, the row above it taken):
                // a caption moves back toward its own middle as far as its lines still fit there
                centreY = if (shape == null && wideFit != null) {
                    toward(l.centreY, wideY) {
                        layout(
                            l,
                            wideFit,
                            wideArea,
                            it,
                            if (wideOne !=
                                null
                            ) {
                                1
                            } else {
                                null
                            },
                        ) !=
                            null
                    }
                } else {
                    wideY
                }
                one = wideOne
                fit = wideFit
            }
        }
        return Plan(l, area, centreY, one != null, fit ?: FIT_MIN)
    }

    /**
     * The one-line size, where a short line written across keeps to one, and the largest size that fits at all, null
     * where none from [FIT_MIN] up does.
     */
    private fun fits(l: Letter, area: Area, centreY: Double): Pair<Int?, Int?> {
        val box = l.textBox
        val top = maxOf(MAX_START, l.glyph.toInt())
        // A short line written across (a name, an age) stays on one line unless that makes it tiny
        val one = if (runs(l.lettering).size <= SHORT_WORDS && box.width > box.height) {
            (top downTo ONE_LINE_MIN).firstOrNull { layout(l, it, area, centreY, 1) != null }
        } else {
            null
        }
        val fit = one ?: (top downTo FIT_MIN).firstOrNull { layout(l, it, area, centreY, null) != null }
        return one to fit
    }

    /**
     * Where above or below [middle] [l]'s lines letter at least a fifth larger than [fit] there when [starved], else as
     * large and with no lone opening word, the largest found and of those the nearest the original text; null where
     * nowhere does.
     */
    private fun placed(l: Letter, area: Area, middle: Double, fit: Int?, starved: Boolean): Pair<Double, Int>? {
        val top = maxOf(MAX_START, l.glyph.toInt())
        val need = if (starved) ceil(MOVE_FOR * (fit ?: FIT_MIN)).toInt() else fit ?: return null
        if (need > top) return null
        val step = maxOf(PLACE_STEP, l.glyph / 3)
        // Only where a block could still reach the original's box (over): its tallest is a line a word at the top size.
        // Empty rows within that are passed over, so paper past a drawing's or a strip's gap is tried too
        val half = words(l.lettering).size * top * LINE_HEIGHT / 2 + maxOf(l.glyph, PLACE_STEP)
        val from = l.textBox.top - half
        val to = l.textBox.bottom + half
        var best: Pair<Double, Int>? = null
        for (dir in intArrayOf(-1, 1)) {
            var y = middle + dir * step
            while (y in from..to) {
                if (area.across(y) == null) {
                    y += dir * step
                    continue
                }
                val f = (top downTo need).firstOrNull { size ->
                    layout(l, size, area, y, null)?.let { (starved || !strands(it)) && over(it, l) } == true
                }
                if (f != null && (
                        best == null || f > best.second ||
                            (f == best.second && abs(y - l.centreY) < abs(best.first - l.centreY))
                        )
                ) {
                    best = y to f
                }
                y += dir * step
            }
        }
        return best
    }

    // Lines moved off the middle stay over their original, within a glyph of its box, or a shape that runs on past the
    // bubble (paper beside an open outline) would carry them off to text that is not theirs
    private fun over(lines: List<LetterLine>, l: Letter): Boolean {
        val b = l.textBox
        val reach = maxOf(l.glyph, PLACE_STEP)
        val bottom = lines.last().top + lines.last().size * LINE_HEIGHT
        return lines.all {
            val half = width(it) / 2
            it.mid - half >= b.left - reach && it.mid + half <= b.right + reach
        } &&
            bottom > b.top - reach && lines.first().top < b.bottom + reach
    }

    // A lone word over a line of three or more: the first row sits in a narrow strip of the shape
    private fun strands(lines: List<LetterLine>?): Boolean =
        lines != null && lines.size > 1 && words(lines[0].text).size == 1 && words(lines[1].text).size >= 3

    // The size a letter is capped at: near the page's typical bubble, never under most of the original's own glyph size
    private fun limit(l: Letter, typical: Double) = if (l.ownSize) {
        OWN_SHARE * l.glyph
    } else {
        maxOf(if (l.bubble != 0) 1.15 * typical else 0.75 * typical, OWN_SHARE * l.glyph)
    }

    private fun place(plan: Plan, fit: Int, typical: Double, letters: List<Letter>, page: Page): List<LetterLine> {
        val l = plan.letter
        val cap = if (plan.oneLine) 1 else null
        var size = (minOf(fit.toDouble(), limit(l, typical)).toInt() downTo SIZE_MIN)
            .firstOrNull { layout(l, it, plan.area, plan.centreY, cap) != null } ?: return floor(plan, page)
        var lines = layout(l, size, plan.area, plan.centreY, cap)!!
        val largest = lines
        // Smaller while the lines would land on another region's text (a caption across this bubble's edge); one lettered
        // on its own box, for want of room in its share of the bubble, gives way to the bubble's other text too
        while (l.bubble != 0 && hits(lines, l, letters, within = plan.area.onArt) && size > HIT_MIN) {
            layout(l, size - 1, plan.area, plan.centreY, cap)?.let { lines = it }
            size--
        }
        // On its own box, smaller for nothing where they land on it at every size
        return if (l.bubble != 0 && plan.area.onArt && hits(lines, l, letters, within = true)) largest else lines
    }

    /**
     * English that fits at no size, at the smallest size anyway: the area let out only as far as the words need and
     * the lines centred on it, so most of the lettering stays inside. Rows past the area's ends take its nearest row.
     */
    private fun floor(plan: Plan, page: Page): List<LetterLine> {
        // No line is wider than the area's widest row let out by k each side, so the widest word sets where to start
        val widestWord = words(plan.letter.lettering).maxOf { widthOf(it, SIZE_MIN, plan.letter.caption) }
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
            layout(plan.letter, SIZE_MIN, loose, plan.centreY, null)?.let { return it }
        }
        return emptyList()
    }

    // The first height from [from] to [to], a pixel at a time, that [fits], else [to]
    private fun toward(from: Double, to: Double, fits: (Double) -> Boolean): Double {
        val step = if (to >= from) 1.0 else -1.0
        var y = from
        while ((to - y) * step > 0) {
            if (fits(y)) return y
            y += step
        }
        return to
    }

    // [area] held between [left] and [right]
    private fun across(area: Area, left: Double, right: Double) = object : Area {
        override val onArt = area.onArt
        override val widest = minOf(area.widest, right - left)
        override fun across(y: Double) = area.across(y)?.let { (from, to) ->
            (maxOf(from, left) to minOf(to, right)).takeIf { it.first < it.second }
        }
    }

    /**
     * The lines [text] takes at [size] centred on [centreY], or null where it does not fit in [maxLines] or fewer. On
     * art, as many sentences as lines go one to a line where each fits, as a sound effect's rows were lettered.
     */
    private fun layout(l: Letter, size: Int, area: Area, centreY: Double, maxLines: Int?): List<LetterLine>? {
        val lineHeight = size * LINE_HEIGHT
        val words = words(l.lettering)
        for (n in 1..minOf(words.size, maxLines ?: words.size)) {
            val top = centreY - n * lineHeight / 2
            val spans = ArrayList<Pair<Double, Double>>(n)
            for (k in 0 until n) {
                val lo = area.across(top + k * lineHeight) ?: break
                val hi = area.across(top + (k + 1) * lineHeight) ?: break
                spans += maxOf(lo.first, hi.first) to minOf(lo.second, hi.second)
            }
            if (spans.size < n) continue
            // Every line on one axis, as a letterer keeps a balloon's lines, not each on its own span's middle
            val axis = axisOf(spans)
            if (area.onArt && n > 1) {
                sentences(words).takeIf { it.size == n }?.let { rows ->
                    val lines = rows.mapIndexed { k, row ->
                        val (left, right) = reach(spans[k], axis) ?: return@let
                        if (widthOf(row, size, l.caption) > right - left) return@let
                        LetterLine(row, (left + right) / 2, top + k * lineHeight, size, area.onArt, caption = l.caption)
                    }
                    return lines
                }
            }
            val lines = mutableListOf<LetterLine>()
            var i = 0
            for (k in 0 until n) {
                val (left, right) = reach(spans[k], axis) ?: break
                val line = mutableListOf<String>()
                while (i < words.size &&
                    widthOf(join(line + words[i]), size, l.caption) <= right - left
                ) {
                    line += words[i++]
                }
                if (line.isEmpty()) break
                lines += LetterLine(
                    join(line),
                    (left + right) / 2,
                    top + k * lineHeight,
                    size,
                    area.onArt,
                    caption = l.caption,
                )
            }
            if (i == words.size && lines.size == n) return lines
        }
        return null
    }

    private fun widthOf(text: String, size: Int, caption: Boolean) =
        (if (caption) captionMeasure else measure).width(text, size)

    private fun width(line: LetterLine) = widthOf(line.text, line.size, line.caption)

    // Whether [lines] land on another region's text, one in [l]'s own bubble counted only where asked [within] it
    private fun hits(
        lines: List<LetterLine>,
        l: Letter,
        letters: List<Letter>,
        within: Boolean,
    ): Boolean = lines.any { line ->
        val w = width(line)
        val left = line.mid - w / 2
        val right = line.mid + w / 2
        val bottom = line.top + line.size * LINE_HEIGHT
        letters.any { o ->
            val b = o.textBox
            o !== l && (within || o.bubble != l.bubble) &&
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
        fun has(x: Int, y: Int) = win.holds(x, y) && mask[win.localIndex(x, y)]
    }

    /**
     * The bubble's shape, split with any other region in it: stacked lines straight across, a joined bubble's lobes by
     * nearest text.
     */
    private fun splitShape(i: Int, letters: List<Letter>, page: Page): Shape? {
        val l = letters[i]
        val own = page.boxOf(l.bubble) ?: return null
        val win = own.grown(1, within = page.bounds)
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
        val near = box.grown(r, within = page.bounds)
        val shade = ShapeOps.percentile(
            IntArray(shape.mask.count { it }).also { values ->
                var n = 0
                for (k in shape.mask.indices) {
                    if (shape.mask[k]) values[n++] = page.gray[shape.win.pageIndex(k, page.width)]
                }
            },
            50.0,
        )
        fun inNear(k: Int) = page.gray[near.pageIndex(k, page.width)]
        // On [near]'s own grid
        val paper = MaskOps.components(
            Mask.page(near.width, near.height, BooleanArray(near.area) { abs(inNear(it) - shade) < SHADE }),
            eight = false,
        )
        val joined = (0 until near.area).filter { k ->
            paper.label(k) != 0 && shape.has(near.left + k % near.width, near.top + k / near.width)
        }.map { paper.label(it) }.toSet()
        val win = (shape.win union near).grown(1, within = page.bounds)
        return Shape(
            win,
            BooleanArray(win.area) { k ->
                val x = win.left + k % win.width
                val y = win.top + k / win.width
                val inPaper = near.holds(x, y) && paper.label(near.localIndex(x, y)) in joined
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
    private fun shapeArea(shape: Shape, steps: Int, page: Page, centreX: Double): Pair<Area, Double>? {
        val win = shape.win
        val mask = shape.mask
        // On the window's own grid: its one pixel of margin keeps the window's edge from counting as the page's
        val eroded = ShapeOps.erode(Mask.page(win.width, win.height, mask), 2 * steps + 1).toPage()
        // In a bubble with a drawing the erase kept, kept as far from it as from the outline, a row takes only its run
        // on the original text's side, so no line crosses the drawing and the rows keep to one side of it
        val drawn = Mask.page(
            win.width,
            win.height,
            BooleanArray(win.area) { k ->
                page.drawings[win.pageIndex(k, page.width)]
            },
        )
        val blocked = if (drawn.isEmpty()) null else MaskOps.dilate(drawn, 2 * steps + 1).toPage()
        val cx = centreX - win.left
        fun off(from: Int, to: Int) = if (cx < from) {
            from - cx
        } else if (cx > to) {
            cx - to
        } else {
            0.0
        }
        val rows = Array(win.height) { y ->
            val row = y * win.width
            var first = -1
            var last = -1
            var from = -1
            for (x in 0..win.width) {
                val open = x < win.width && eroded[row + x] && blocked?.get(row + x) != true
                if (open && from < 0) from = x
                if (open || from < 0) continue
                if (first < 0) first = from
                val nearer = off(from, x - 1) < off(first, last) ||
                    (off(from, x - 1) == off(first, last) && x - 1 - from > last - first)
                if (blocked == null) {
                    last = x - 1
                } else if (last < 0 || nearer) {
                    first = from
                    last = x - 1
                }
                from = -1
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

    /** Whether [l] keeps the pixel at [x], [y] of a bubble it shares with [o]. */
    private fun keeps(l: Letter, o: Letter, x: Int, y: Int): Boolean {
        val a = l.textBox
        val b = o.textBox
        if (-a.gapX(b) > 0.5 * minOf(a.width, b.width)) {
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

    /**
     * The art around a caption: its box grown by its longer side, each row running out from the box's middle until a
     * bubble's paper or another region's text, over the unbroken rows round the box's middle.
     */
    private fun widerCaptionArea(l: Letter, letters: List<Letter>, page: Page): Pair<Area, Double>? {
        val box = l.textBox
        val near = box.grown(maxOf(box.width, box.height), within = page.bounds)
        val others = letters.filter { it !== l }.map { it.textBox.grown(HIT_MARGIN, within = page.bounds) }
            .filter { it.overlaps(near) }
        val mid = (box.left + box.right) / 2
        fun free(x: Int, y: Int) = page.labels[y * page.width + x] == 0 &&
            others.none { it.holds(x, y) }
        fun span(y: Int): Pair<Double, Double>? {
            if (!free(mid, y)) return null
            var first = mid
            while (first > near.left && free(first - 1, y)) first--
            var last = mid
            while (last < near.right - 1 && free(last + 1, y)) last++
            return first.toDouble() to last.toDouble()
        }
        val middle = (box.top + box.bottom) / 2
        if (middle < near.top || middle >= near.bottom) return null
        val rows = mutableMapOf(middle to (span(middle) ?: return null))
        var from = middle
        while (from > near.top) {
            rows[from - 1] = span(from - 1) ?: break
            from--
        }
        var to = middle
        while (to < near.bottom - 1) {
            rows[to + 1] = span(to + 1) ?: break
            to++
        }
        val area = object : Area {
            override val onArt = true
            override val widest = rows.values.maxOf { it.second - it.first }
            override fun across(y: Double): Pair<Double, Double>? = rows[y.toInt()]
        }
        return area to (from + to) / 2.0
    }

    internal companion object {
        const val LINE_HEIGHT = 1.12
        const val DARK_GROUND = 110
        const val MAX_START = 44
        const val SHORT_WORDS = 3
        const val ONE_LINE_MIN = 12
        const val FIT_MIN = 10
        const val SIZE_MIN = 8
        const val HIT_MIN = 10
        const val HIT_MARGIN = 6

        // Glyphs this close are one caption's lines
        const val SAME_GLYPH = 1.3

        // Lettering under this share of the page's width reads poorly on a phone: on a murim strip the body lettered
        // from 21 to 35 px of 690, and below a gap only crammed bubbles, glosses and credits at 11 to 17
        const val CRAMPED = 0.026

        // A wide page's body letters far under that share (15 to 25 px of 1050), so a line counts as cramped only under
        // this share of the size it is capped at too: on the test pages only crammed bubbles fell under it
        const val ROOM = 0.5

        /** A bubble's lettering below this share of the original's glyph size looks for more paper. */
        const val WIDEN_BELOW = 0.6

        // Lettering is never sized under this share of the original's glyph for want of a typical size
        const val OWN_SHARE = 0.8

        // A caption widened onto the art for size letters up to this share of its original's glyph
        const val ART_SHARE = 0.5

        // A placement off a bubble's middle is taken for lettering a fifth larger, tried every third of a glyph
        const val MOVE_FOR = 1.2
        const val PLACE_STEP = 4.0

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
            val near = maxOf(0, x.gapX(y)) <= maxOf(x.width, y.width)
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

        /** [words] as sentences, each ending at a word that ends in a full stop, a "!", a "?" or an ellipsis. */
        fun sentences(words: List<String>): List<String> {
            val out = mutableListOf<String>()
            var from = 0
            for (i in words.indices) {
                if (i == words.lastIndex || (words[i].trimEnd('"', '\'', ')').lastOrNull() ?: ' ') in SENTENCE_ENDS) {
                    out += join(words.subList(from, i + 1))
                    from = i + 1
                }
            }
            return out
        }

        private const val SENTENCE_ENDS = ".!?…"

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

/**
 * The axis a block's lines centre on, Koharu's rule: of the lines' spans' middles, the one the most lines reach out
 * from on both sides, then the one they reach furthest from, so a notch, a tail or one wide line cannot pull it
 * aside. The first such middle from the top wins a tie.
 */
internal fun axisOf(spans: List<Pair<Double, Double>>): Double {
    var best = 0.0
    var bestRows = -1
    var bestLength = -1.0
    val tried = HashSet<Double>()
    for (span in spans) {
        val axis = (span.first + span.second) / 2
        if (!tried.add(axis)) continue
        var rows = 0
        var length = 0.0
        for (other in spans) {
            val r = reach(other, axis) ?: continue
            rows++
            length += r.second - r.first
        }
        if (rows > bestRows || (rows == bestRows && length > bestLength)) {
            best = axis
            bestRows = rows
            bestLength = length
        }
    }
    return best
}

/** The part of [span] as far each side of [axis] as the nearer end, null where [span] does not hold [axis]. */
internal fun reach(span: Pair<Double, Double>, axis: Double): Pair<Double, Double>? {
    val d = minOf(axis - span.first, span.second - axis)
    return if (d > 0) (axis - d) to (axis + d) else null
}
