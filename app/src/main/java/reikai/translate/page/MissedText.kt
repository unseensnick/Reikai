package reikai.translate.page

import reikai.translate.page.image.Box
import reikai.translate.page.image.MaskOps
import reikai.translate.page.image.TextBlocks

/**
 * Text a whole-page read left out: the detector's blocks no region's box touches. A model reading a page whole
 * sometimes runs two bubbles of one sentence into one region and boxes only one of them, so the other keeps its
 * original and the translation lands in the wrong bubble.
 */
internal object MissedText {

    /** The page's missed blocks in pixels, and its glyph size, which the crops around them are padded by. */
    class Found(val blocks: List<Box>, val glyph: Int)

    fun find(lines: List<Box>, regions: List<PageRegion>, width: Int, height: Int): Found {
        val glyph = TextBlocks.glyphOf(lines)
        // Lines a glyph apart join into a block: a bubble's columns, a caption's lines
        val core = TextBlocks.coreOf(lines, width, height)
        val joined = MaskOps.components(MaskOps.dilate(core, glyph), eight = true)
        // A box read as no letters at all (a lone "!!") hides no text: a column it overlaps is still read. One read in
        // any script covers its own, so a Latin-script page asks nothing more
        val covered = coveredBy(regions.filter { r -> r.original.any(Char::isLetterOrDigit) }, width, height)
        val blocks = joined.parts.mapIndexedNotNull { i, part ->
            // A stray mark, not a line of text
            if (part.pixels < STRAY * glyph * glyph) return@mapIndexedNotNull null
            var inside = 0
            for (y in part.box.top until part.box.bottom) {
                for (x in part.box.left until part.box.right) {
                    val at = y * width + x
                    if (joined.label(at) == i + 1 && covered[at]) inside++
                }
            }
            part.box.takeIf { inside <= COVERED * part.pixels }
        }
        return Found(blocks, glyph)
    }

    /**
     * On an overlaid page, the blocks of what no region covers: a note beside a bubble often shares a detector line
     * with the bubble's text, which [find]'s grouping joins into the bubble's own block, so each line is cut to its
     * uncovered part before the rest are grouped, and the note keeps its own first row.
     */
    fun findBeside(lines: List<Box>, regions: List<PageRegion>, width: Int, height: Int): Found {
        val covered = coveredBy(regions, width, height)
        val free = lines.mapNotNull { line -> uncovered(line, covered, width) }
        return Found(find(free, emptyList(), width, height).blocks, TextBlocks.glyphOf(lines))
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
            val gap = maxOf(0, maxOf(r.left, block.left) - minOf(r.right, block.right)) +
                maxOf(0, maxOf(r.top, block.top) - minOf(r.bottom, block.bottom))
            if (gap < best) {
                near = i
                best = gap
            }
        }
        return near
    }

    /**
     * Whether [region] is boxed where the detector found no text and its original repeats one of [regions] boxed on
     * text: a model's box can sit lines off its caption, which the missed-text pass then reads where it is, and the
     * stray box would be erased and lettered over the art. A short line can repeat by chance (うん in 思うんだ),
     * so the caller asks the stray's own crop before dropping it.
     */
    fun isStray(region: PageRegion, regions: List<PageRegion>, lines: List<Box>, width: Int, height: Int): Boolean {
        fun onText(r: PageRegion) = touches(r.box.inPixels(width, height), lines)
        return !onText(region) && regions.any { onText(it) && repeats(region.original, it.original) }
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
            hasOriginal(r.original) || r.box.inPixels(width, height).let { b ->
                // One more, as touching is strict, so a line exactly a glyph off counts as within it
                val reach = glyph + 1
                touches(Box(b.left - reach, b.top - reach, b.right + reach, b.bottom + reach), lines)
            }
        }
    }

    private fun touches(b: Box, lines: List<Box>) =
        lines.any { it.left < b.right && b.left < it.right && it.top < b.bottom && b.top < it.bottom }

    /** Whether [language] is written in the scripts [hasOriginal] reads, so a real region's original holds them. */
    fun isWrittenInOriginal(language: String) = language.substringBefore('-').lowercase() in ORIGINAL_LANGUAGES

    /** Whether the language [name] (its English name, as a prompt gives it) is written in such a script. */
    fun namesOriginalScript(name: String) = ORIGINAL_NAMES.any { name.trim().lowercase().startsWith(it) }

    /** Whether [text] holds characters of a script the pipeline letters over: kana, CJK ideographs or Hangul. */
    fun hasOriginal(text: String) = ORIGINAL.containsMatchIn(text)

    /** Whether [region]'s original went without English: answered blank, or handed back as its own words. */
    fun unanswered(region: PageRegion) = hasOriginal(region.original) &&
        (region.lettering.isBlank() || region.lettering.trim() == region.original.trim())

    /** Whether most of [text]'s original characters are in [other]: a split that handed a region another's bubble. */
    fun repeats(text: String, other: String): Boolean {
        val mine = ORIGINAL.findAll(text).map { it.value }.toSet()
        val theirs = ORIGINAL.findAll(other).map { it.value }.toSet()
        return mine.isNotEmpty() && (mine intersect theirs).size >= REPEAT * mine.size
    }

    /**
     * Whether [text]'s original characters run, in order and unbroken, inside [other]'s: the same words, where
     * [repeats] counts a share of characters, which kana alone give two unrelated lines (好きなものや, 嫌いなものが).
     * Small kana and the long-vowel mark are read plain, as two reads of one line differ there (いねぇ, いねえ).
     */
    fun within(text: String, other: String): Boolean {
        val mine = plain(text)
        return mine.isNotEmpty() && mine in plain(other)
    }

    /**
     * [regions] without one whose original another region overlapping its box already holds in order: a crop answer
     * that hands a region several bubbles' text, one of them read already, comes back split into that bubble twice.
     * Of two the same, the first stays. A line under [REPEATED] characters stays, as a short one (え, あっ) can sit
     * inside a longer neighbour by chance.
     */
    fun withoutRepeated(regions: List<PageRegion>, width: Int, height: Int): List<PageRegion> {
        val boxes = regions.map { it.box.inPixels(width, height) }
        val dropped = mutableSetOf<Int>()
        for (i in regions.indices) {
            val a = boxes[i]
            dropped += regions.indices.filter { j ->
                val b = boxes[j]
                j != i && i !in dropped && j !in dropped && plain(regions[j].original).length >= REPEATED &&
                    a.left < b.right && b.left < a.right && a.top < b.bottom && b.top < a.bottom &&
                    within(regions[j].original, regions[i].original)
            }
        }
        return regions.filterIndexed { i, _ -> i !in dropped }
    }

    private fun plain(text: String) = ORIGINAL.findAll(text).joinToString("") { it.value }
        .filter { it != LONG_VOWEL }
        .map { SMALL_KANA.indexOf(it).let { k -> if (k < 0) it else FULL_KANA[k] } }
        .joinToString("")

    private val ORIGINAL_LANGUAGES = setOf("ja", "zh", "ko")
    private const val SMALL_KANA = "ぁぃぅぇぉっゃゅょゎァィゥェォッャュョヮ"
    private const val FULL_KANA = "あいうえおつやゆよわアイウエオツヤユヨワ"
    private const val LONG_VOWEL = 'ー'
    private const val REPEATED = 3
    private val ORIGINAL_NAMES = setOf("japanese", "chinese", "korean")
    private val ORIGINAL = Regex("[぀-ヿ㐀-鿿가-힯]")
    private const val STRAY = 4
    private const val COVERED = 0.2f
    private const val NEAR = 3
    private const val REPEAT = 0.6f
}
