package reikai.translate.page

import reikai.translate.SoundMarks
import reikai.translate.TargetScripts
import reikai.translate.page.image.Box
import reikai.translate.page.image.MaskOps
import reikai.translate.page.image.TextBlocks
import java.lang.Character.UnicodeBlock
import java.lang.Character.UnicodeScript

/**
 * Text an overlaid page's whole read left out (the detector's blocks no region covers), and which text is in the
 * scripts the pipeline letters over.
 */
internal object MissedText {

    /** The page's uncovered blocks in pixels, and its glyph size, which the crops around them are padded by. */
    class Found(val blocks: List<Box>, val glyph: Int)

    // Lines up to a glyph apart join into a block: a bubble's columns, a caption's lines; a stray mark is no block. A
    // k-wide kernel joins gaps under k, so a glyph's gap takes one past it
    private fun blocks(lines: List<Box>, width: Int, height: Int): List<Box> {
        val glyph = TextBlocks.glyphOf(lines)
        val core = TextBlocks.coreOf(lines, width, height)
        val joined = MaskOps.components(MaskOps.dilate(core, glyph + 1), eight = true)
        return joined.parts.filter { it.pixels >= STRAY * glyph * glyph }.map { it.box }
    }

    /**
     * On an overlaid page, the blocks of what no region covers: a note beside a bubble often shares a detector line
     * with the bubble's text, which grouping lines into blocks joins into the bubble's own block, so each line is cut to its
     * uncovered part before the rest are grouped, and the note keeps its own first row.
     */
    fun findBeside(lines: List<Box>, regions: List<PageRegion>, width: Int, height: Int): Found {
        val covered = coveredBy(regions, width, height)
        val free = lines.mapNotNull { line -> uncovered(line, covered, width) }
        return Found(blocks(free, width, height), TextBlocks.glyphOf(lines))
    }

    // [line] cut to its longest stretch along its length where most of its thickness is uncovered, null when none is
    private fun uncovered(line: Box, covered: BooleanArray, width: Int): Box? {
        val across = line.width >= line.height
        val (from, to) = if (across) line.left to line.right else line.top to line.bottom
        val thickness = if (across) line.height else line.width

        fun freeAt(p: Int): Boolean {
            var open = 0
            for (q in 0 until thickness) {
                val at = if (across) (line.top + q) * width + p else p * width + line.left + q
                if (!covered[at]) open++
            }
            return 2 * open >= thickness
        }

        var best: IntRange? = null
        var start = -1
        for (p in from..to) {
            val free = p < to && freeAt(p)
            if (free && start < 0) start = p
            if (!free && start >= 0) {
                if (best == null || p - start > best.count()) best = start until p
                start = -1
            }
        }
        val run = best ?: return null
        return if (across) {
            Box(run.first, line.top, run.last + 1, line.bottom)
        } else {
            Box(line.left, run.first, line.right, run.last + 1)
        }
    }

    // A region's box and its lettering's, as read
    private fun coveredBy(regions: List<PageRegion>, width: Int, height: Int): BooleanArray {
        val covered = BooleanArray(width * height)
        for (box in regions.flatMap { listOfNotNull(it.box, it.letterBox) }.map { it.inPixels(width, height) }) {
            for (y in box.top until box.bottom) covered.fill(true, y * width + box.left, y * width + box.right)
        }
        return covered
    }

    /** The region nearest [block], within a few times its size: the one most likely to have swallowed its text. */
    fun nearest(block: Box, regions: List<PageRegion>, width: Int, height: Int): Int? {
        var near: Int? = null
        var best = NEAR * maxOf(block.width, block.height)
        regions.forEachIndexed { i, region ->
            val r = region.box.inPixels(width, height)
            val gap = r.edgeGap(block)
            if (gap < best) {
                near = i
                best = gap
            }
        }
        return near
    }

    /**
     * [regions] without one a model invented: no original read, and no detector text within a glyph of its box, as
     * a sound effect it added over bare art. A box drifted off its caption sits within the glyph; a real lettering
     * the detector missed, a stylised sound effect say, keeps its original. With no text found, nothing is dropped.
     */
    fun withoutInvented(regions: List<PageRegion>, lines: List<Box>, width: Int, height: Int): List<PageRegion> {
        if (lines.isEmpty()) return regions
        val glyph = TextBlocks.glyphOf(lines)
        return regions.filter { r ->
            isLettering(r.original) || r.box.inPixels(width, height).let { b ->
                // One more, as touching is strict, so a line exactly a glyph off counts as within it
                val reach = glyph + 1
                touches(Box(b.left - reach, b.top - reach, b.right + reach, b.bottom + reach), lines)
            }
        }
    }

    private fun touches(b: Box, lines: List<Box>) =
        lines.any { it.overlaps(b) }

    /** Whether [language] is written in the scripts [hasOriginal] reads, so a real region's original holds them. */
    fun isWrittenInOriginal(language: String) = language.substringBefore('-').lowercase() in ORIGINAL_LANGUAGES

    /** Whether [text] holds letters of a script the pipeline letters over ([TargetScripts.originalsOf]). */
    fun hasOriginal(text: String) = TargetScripts.originalsOf(text).isNotEmpty()

    /**
     * [text]'s lines as one: run together, as Japanese and Chinese are written, but a space before a Korean line, since
     * Korean is lettered broken at its spaces.
     */
    fun oneLine(text: String): String = text.lines().map { it.trim() }.filter { it.isNotEmpty() }
        .reduceOrNull { a, b -> if (isKorean(a) && isKorean(b.take(1))) "$a $b" else a + b }
        .orEmpty()

    /** Whether [text] holds Hangul, which only Korean is written in. */
    fun isKorean(text: String) = UnicodeScript.HANGUL in TargetScripts.originalsOf(text)

    /** Whether [region]'s original got no answer into [to] at all ([RegionAnswer.missing]), or was never read. */
    fun unanswered(region: PageRegion, to: String) = region.unread ||
        RegionAnswer.missing(region.original, region.lettering, to)

    /**
     * [unanswered] as a page ends by it: not for a line of [SoundMarks] alone, which its punctuation answers, nor for a
     * spot its own read found empty ([PageRegion.foundEmpty]). A read asks [unanswered] instead of one outside a bubble,
     * or a stroke of the art read as such a mark would pass for text.
     */
    fun isLeftOut(region: PageRegion, to: String) = region.unread ||
        (!region.foundEmpty && unanswered(region, to) && SoundMarks.answerTo(region.original, to) == null)

    /**
     * The glyphs [text] is lettered in, one a character: kana, the kana blocks' marks (ー, ・), CJK ideographs and Hangul
     * syllables. A count for sizing what is drawn, held to the blocks the recorded test pages need counted (see
     * manga-page-translation.md); whether the text is original is [hasOriginal]'s question, which marks do not answer.
     */
    fun glyphsOf(text: String) = text.codePoints().filter(::isGlyph).count().toInt()

    /**
     * Whether [text] is lettering at all: an original letter, or a glyph [glyphsOf] counts. A scream drawn as ーー! or
     * ・・・ is, though it holds no original to answer, so every read keeps or drops a block by this and asks
     * [hasOriginal] only of what needs an answer.
     */
    fun isLettering(text: String) = hasOriginal(text) || text.codePoints().anyMatch(::isGlyph)

    fun isGlyph(codePoint: Int) = UnicodeBlock.of(codePoint) in GLYPH_BLOCKS

    private val GLYPH_BLOCKS = setOf(
        UnicodeBlock.HIRAGANA,
        UnicodeBlock.KATAKANA,
        UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS,
        UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS_EXTENSION_A,
        UnicodeBlock.HANGUL_SYLLABLES,
    )
    private val ORIGINAL_LANGUAGES = setOf("ja", "zh", "ko")
    private const val STRAY = 4
    private const val NEAR = 3
}
