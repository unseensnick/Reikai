package reikai.translate.page

import reikai.translate.page.image.Box
import reikai.translate.page.image.Components
import reikai.translate.page.image.MaskOps
import reikai.translate.page.image.TextBlocks

/**
 * A model reading a page whole often lists a caption of horizontal lines a line or two at a time, its boxes drifted a
 * line off the text. Read so, two regions land on one line and the last is left as it was, each part is translated as
 * a fragment and lettered at its own size. So regions over one block of the detector's text, none taller than the
 * block, become one.
 */
internal object LineRegions {

    fun joined(lines: List<Box>, input: List<PageRegion>, width: Int, height: Int): List<PageRegion> {
        if (lines.isEmpty()) return input
        val glyph = TextBlocks.glyphOf(lines)
        // Lines within two glyphs of each other, as the erase groups them: a caption's lines, a bubble's columns
        val core = TextBlocks.coreOf(lines, width, height)
        val blocks = MaskOps.components(MaskOps.dilate(core, width, height, 2 * glyph), width, height, eight = true)
        val linesOf = lines.groupBy { blocks.labels[(it.top + it.bottom) / 2 * width + (it.left + it.right) / 2] }
        val regions = input.flatMap { split(it, linesOf, width, height) }
        val blockOf = regions.map {
            val box = it.box.inPixels(width, height)
            if (it.lettering.isBlank()) {
                null
            } else {
                // A box taller than the block it covers is a bubble's, not part of a caption
                blockOf(box, blocks, glyph, width)?.takeIf { k ->
                    val of = linesOf[k].orEmpty()
                    of.isNotEmpty() && box.height <= of.maxOf { l -> l.bottom } - of.minOf { l -> l.top } + 2 * glyph
                }
            }
        }
        val members = regions.indices
            .groupBy { blockOf[it] }
            .filter { (block, of) -> block != null && of.size > 1 && oneCaption(linesOf[block].orEmpty()) }
            .values
        val joinedAt = members.associateBy { it.first() }
        val dropped = members.flatMap { it.drop(1) }.toSet()
        return regions.indices.filter { it !in dropped }.map { i ->
            val of = joinedAt[i] ?: return@map regions[i]
            val boxes = of.map { regions[it].box.inPixels(width, height) } + linesOf.getValue(blockOf[i]!!)
            PageRegion(
                Box(
                    boxes.minOf { it.left },
                    boxes.minOf { it.top },
                    boxes.maxOf { it.right },
                    boxes.maxOf { it.bottom },
                ).onPage(width, height),
                of.joinToString(" ") { regions[it].original.trim() },
                of.joinToString(" ") { regions[it].lettering.trim() },
                letterBox = null,
            )
        }
    }

    // A region whose box takes in the text of several blocks (a caption's last line and the sound effect under it, a
    // panel's two bubbles read as one) is a region per block: with a line of its original and of its English for each,
    // the lines taken top to bottom, or else with no text, for each block to be read alone
    private fun split(region: PageRegion, linesOf: Map<Int, List<Box>>, width: Int, height: Int): List<PageRegion> {
        val box = region.box.inPixels(width, height)
        val taken = linesOf.filterKeys { it != 0 }.values.flatMap(::apart).filter { of ->
            of.all { box.left <= (it.left + it.right) / 2 && (it.left + it.right) / 2 < box.right } &&
                of.all { box.top <= (it.top + it.bottom) / 2 && (it.top + it.bottom) / 2 < box.bottom }
        }.sortedBy { of -> of.minOf { it.top } }
        val originals = region.original.lines().map { it.trim() }.filter { it.isNotEmpty() }
        val english = region.lettering.lines().map { it.trim() }.filter { it.isNotEmpty() }
        if (taken.size < 2) return listOf(region)
        val paired = originals.size == taken.size && english.size == taken.size
        return taken.indices.map { k ->
            val of = taken[k]
            PageRegion(
                Box(of.minOf { it.left }, of.minOf { it.top }, of.maxOf { it.right }, of.maxOf { it.bottom })
                    .onPage(width, height),
                if (paired) originals[k] else "",
                if (paired) english[k] else "",
                letterBox = null,
            )
        }
    }

    // A block's lines in the groups that stand apart across their run: two bubbles side by side can sit closer than
    // the two glyphs that join a block, but their gap is still well wider than a line and than the spacing inside each
    private fun apart(lines: List<Box>): List<List<Box>> {
        val upright = lines.sumOf { it.height } >= lines.sumOf { it.width }
        fun from(b: Box) = if (upright) b.left else b.top
        fun to(b: Box) = if (upright) b.right else b.bottom
        val runs = mutableListOf<MutableList<Box>>()
        for (line in lines.sortedBy(::from)) {
            if (runs.isEmpty() || from(line) > runs.last().maxOf(::to)) {
                runs += mutableListOf(line)
            } else {
                runs.last() += line
            }
        }
        val gaps = runs.zipWithNext { a, b -> b.minOf(::from) - a.maxOf(::to) }
        val line = TextBlocks.glyphOf(lines)
        val groups = mutableListOf(runs.first())
        for (k in gaps.indices) {
            val others = gaps.filterIndexed { i, _ -> i != k }.sorted()
            val spacing = others.getOrElse((others.size - 1) / 2) { 0 }
            if (gaps[k] > APART * line && gaps[k] > SPACED * spacing) {
                groups += runs[k + 1]
            } else {
                groups.last() += runs[k + 1]
            }
        }
        return groups
    }

    // The block a box covers most, or failing that the nearest within a glyph
    private fun blockOf(box: Box, blocks: Components, glyph: Int, width: Int): Int? {
        val counts = HashMap<Int, Int>()
        for (y in box.top until box.bottom) {
            for (x in box.left until box.right) {
                val label = blocks.labels[y * width + x]
                if (label != 0) counts.merge(label, 1, Int::plus)
            }
        }
        if (counts.isNotEmpty()) return counts.entries.sortedBy { it.key }.maxBy { it.value }.key
        return blocks.parts.indices
            .map { it + 1 to gap(box, blocks.parts[it].box) }
            .filter { it.second <= glyph }
            .minByOrNull { it.second }?.first
    }

    // Horizontal lines of one size: a name over an age, its lines of two sizes, stays apart, as do vertical columns
    private fun oneCaption(lines: List<Box>): Boolean {
        if (lines.isEmpty() || lines.any { it.width <= it.height }) return false
        val sizes = lines.map { it.height }
        return sizes.max() <= SAME_SIZE * sizes.min()
    }

    private fun gap(a: Box, b: Box) = maxOf(0, maxOf(a.left, b.left) - minOf(a.right, b.right)) +
        maxOf(0, maxOf(a.top, b.top) - minOf(a.bottom, b.bottom))

    private const val SAME_SIZE = 1.5f
    private const val APART = 1.5
    private const val SPACED = 3
}
