package reikai.domain.novel

import reikai.domain.chapter.ChapterCandidates
import reikai.domain.chapter.ChapterLanguage
import reikai.domain.chapter.CopyMark
import reikai.domain.chapter.canonicalChapterLabel
import reikai.domain.chapter.chapterWords
import reikai.domain.chapter.eastAsianChapter
import reikai.domain.chapter.foreignChapterWords
import reikai.domain.chapter.isMatchedByHand
import reikai.domain.chapter.isRecognizedChapterNumber
import reikai.domain.chapter.plainChapterNumber
import reikai.domain.chapter.volumeNumberIn
import reikai.domain.merge.ChapterLabel
import reikai.domain.merge.GroupRanking
import reikai.domain.merge.MergedChapterOrder
import reikai.domain.merge.MergedChapters
import reikai.domain.merge.stampedReadingOrder
import reikai.domain.merge.unstitchedChapters
import reikai.domain.novel.model.NovelChapter
import reikai.util.foldDiacritics
import kotlin.math.floor

/**
 * Pure cross-source chapter stitcher for merged novel groups, the novel analogue of
 * [reikai.domain.manga.ChapterAggregation]. Trunk = the preferred source if one is in the group, else the
 * source with the most chapters. Chapters match across sources by [matchKey]: normalized TITLE TEXT when
 * the name has any, else the recognized number. Title-first survives the off-by-one numbers sources
 * disagree on and the title-only MTL sources that ship no number. Each [NovelChapter] keeps its own
 * `novelId`, so it can be read from its origin source.
 */
object NovelChapterAggregation {

    /**
     * The group's chapter list in reading order, plus which merged chapter every input chapter belongs
     * to, for the callers that have to count the group once rather than render it. Each chapter's
     * `sourceOrder` is restamped as its position in that order, which is the only index comparable
     * across the group.
     *
     * @param chaptersByNovel each grouped novel's id mapped to that novel's chapters.
     * @param sourceIdByNovel each grouped novel's id mapped to its source id (for the priority rank).
     * @param preferredSourceIds the global preferred-source ranking, highest priority first.
     * @param memberRanking a per-group override: the member novel ids in the group's trunk order. When
     *   non-empty it ranks members by position and [preferredSourceIds] is ignored, so two members
     *   sharing a source still order distinctly. Empty uses the source list.
     * @param corrections the numbers the user corrected, by chapter id, which outrank what the names show.
     * @param marks the user's own word on which chapters are copies, by chapter id.
     * @return for 0 or 1 novel, the input unchanged.
     */
    fun merge(
        chaptersByNovel: Map<Long, List<NovelChapter>>,
        sourceIdByNovel: Map<Long, String> = emptyMap(),
        preferredSourceIds: List<String> = emptyList(),
        memberRanking: List<Long> = emptyList(),
        corrections: Map<Long, Double> = emptyMap(),
        marks: Map<Long, CopyMark> = emptyMap(),
        sourceLanguages: Map<Long, ChapterLanguage> = emptyMap(),
    ): MergedChapters<NovelChapter> {
        if (chaptersByNovel.size <= 1) {
            return unstitchedChapters(chaptersByNovel.values.firstOrNull().orEmpty()) { it.id }
        }

        val ranked = ranking.walkOrder(chaptersByNovel, sourceIdByNovel, preferredSourceIds, memberRanking)

        // No usable keys on the trunk -> no reliable cross-source matching, so just show its full list.
        val trunk = ranked.first()
        val labels = HashMap<String, ParsedName>()
        fun labelOf(chapter: NovelChapter) = labels.getOrPut(chapter.name) { ParsedName(chapter.name) }

        val corrected = ranked.fold(emptyMap<Long, Double?>()) { all, source ->
            all + carriedCorrections(source.chapters, corrections) { labelOf(it).shown }
        }
        val chapters = ranked.flatMap { it.chapters }
        val names = chapters.associate { chapter ->
            chapter.id to ReadName(chapter, labelOf(chapter), corrected[chapter.id], isRead = chapter.id in corrected)
        }
        if (trunk.chapters.none {
                names.getValue(it.id).key != null
            }
        ) {
            return unstitchedChapters(trunk.chapters) { it.id }
        }

        val titlePlaces by lazy(LazyThreadSafetyMode.NONE) {
            TitlePlaces(ranked.map { source -> source.chapters.map { names.getValue(it.id) } }, { it.key }) { a, b ->
                a.number != null && a.number == b.number && a.volume == b.volume
            }
        }
        val candidates = ChapterCandidates(
            chapters,
            { names.getValue(it.id).number ?: it.chapterNumber },
            { it.name },
            {
                val match = sourceLanguages[it.novelId]?.resolve(it.match) ?: it.match
                if (it.id in corrected) match.copy(corrected = true) else match
            },
            { names.getValue(it.id).key },
            source = { it.novelId },
        )
        val order = MergedChapterOrder<NovelChapter>(
            candidates = candidates,
            isTitle = { (it as String).startsWith(TITLE_KEY_PREFIX) },
            boundsBackwardMatch = true,
            boundsForwardMatch = true,
            numberOf = { names.getValue(it.id).number },
            volumeOf = { names.getValue(it.id).volume },
            isCorrected = { it.id in corrected },
            isSameTitle = { a, b -> names.getValue(a.id).spelling.isOneWith(names.getValue(b.id).spelling) },
            areTwoTitles = { a, b -> titlePlaces.areTwo(names.getValue(a.id), names.getValue(b.id)) },
            markOf = { marks[it.id] },
            keyOf = { names.getValue(it.id).key },
        )
        ranked.forEachIndexed { index, source ->
            order.startSource(source.chapters)
            val isTrunk = index == 0
            for (chapter in source.chapters) {
                // Keep every trunk chapter: the novel stitch collapses no source's own rows, so two
                // sharing a title stay two, a multi-branch source's group copies included (parked.md).
                if (isTrunk) {
                    order.place(chapter)
                    continue
                }
                val existing = order.positionOf(chapter)
                // Already covered, so this source carries on from where its copy sits.
                if (existing >= 0) {
                    order.followTo(existing, chapter)
                    continue
                }
                // Unkeyable siblings the user has not marked drop: nothing identifies or places them. A new
                // title may be a chapter this source alone has, or one the trunk names by number
                // only ("685 Chapter 685"), so the run it sits in decides: by position when it matches
                // the run already there, else by the chapter number both names show.
                if (names.getValue(chapter.id).key != null || marks[chapter.id].isMatchedByHand) order.defer(chapter)
            }
        }
        val stitched = order.result()
        val merged = stampedReadingOrder(stitched.merged) { chapter, position -> chapter.copy(sourceOrder = position) }
        return MergedChapters(merged, stitched.units { it.id })
    }

    // Identical text can describe different releases. Share only facts from the text,
    // keeping stored numbers, corrections and manual coverage on each release.
    private class ParsedName(original: String) {
        private val plain = plainChapterNumber(original)
        private val name = if (plain != null) original else canonicalChapterLabel(original)
        val shown = plain ?: ChapterLabel.chapterNumber(name)
        val title = if (plain != null) "" else normalizedTitle(name)
        val volume = if (plain != null) null else volumeNumberIn(name)
        val fallback by lazy(LazyThreadSafetyMode.NONE) { shownNumbers(name, volume) }
        val spelling by lazy(LazyThreadSafetyMode.NONE) { NovelTitleSpelling(original) }
    }

    private class ReadName(chapter: NovelChapter, private val label: ParsedName, corrected: Double?, isRead: Boolean) {
        private val isUnnumbered = isRead && corrected == null

        // Its own row's name where no number is left to match on, so it is placed and not dropped as unkeyable.
        val key = chapter.match.coverage ?: matchKey(chapter, corrected, label)
            .let { if (isUnnumbered && it?.startsWith(TITLE_KEY_PREFIX) != true) "own:${chapter.id}" else it }
        val number = if (isUnnumbered) null else corrected ?: label.shown
        val volume = label.volume
        val spelling get() = label.spelling
    }

    /**
     * The [corrections] to one source's [chapters], and in a source whose names only show a chapter's place in the
     * list, the same shift on every chapter after one, up to the next: one extra early on puts all of them out, and
     * nothing but the user can say so. A chapter corrected to a part ("39.5") takes no number from those after it.
     * Null is a chapter before the first correction whose place a corrected one now has, so it is no such chapter.
     */
    fun carriedCorrections(chapters: List<NovelChapter>, corrections: Map<Long, Double>): Map<Long, Double?> =
        carriedCorrections(chapters, corrections) { ChapterLabel.chapterNumber(it.name) }

    private inline fun carriedCorrections(
        chapters: List<NovelChapter>,
        corrections: Map<Long, Double>,
        shown: (NovelChapter) -> Double?,
    ): Map<Long, Double?> {
        if (corrections.isEmpty()) return emptyMap()
        val own = corrections.filterKeys(chapters.mapTo(HashSet()) { it.id }::contains)
        if (own.isEmpty()) return own
        if (chapters.indices.any { shown(chapters[it]) != it + 1.0 }) return own
        var shift: Double? = null
        val carried = chapters.indices.mapNotNull { index ->
            val place = index + 1.0
            val corrected = own[chapters[index].id]?.also { shift = floor(it) - place }
            (corrected ?: shift?.plus(place))?.let { chapters[index].id to it }
        }.toMap()
        val taken = carried.values.toSet()
        val displaced = chapters.indices.filter { chapters[it].id !in carried && it + 1.0 in taken }
        return carried + displaced.associate { chapters[it].id to null }
    }

    /** The stitch's ranking, counting rows: the novel stitch collapses no scanlator variants. */
    val ranking = GroupRanking<NovelChapter, String> { it.size.toLong() }

    /**
     * The cross-source identity of a chapter, or null when it has none. Prefers the normalized title
     * text (drops "chapter"/"vol" label words, the leading chapter-number tokens, and punctuation);
     * falls back to the numbers for numeric-only names that have a recognized one. What the stitch pairs sources'
     * chapters on before it places the rest by position.
     */
    fun matchKey(chapter: NovelChapter, corrected: Double? = null): String? =
        matchKey(chapter, corrected, ParsedName(chapter.name))

    private fun matchKey(chapter: NovelChapter, corrected: Double?, label: ParsedName): String? {
        val title = label.title
        if (title.isNotEmpty()) return "$TITLE_KEY_PREFIX$title"
        if (corrected != null) return "n:$corrected"
        if (!isRecognizedChapterNumber(chapter.chapterNumber)) return null
        return "n:${label.shown ?: label.fallback ?: chapter.chapterNumber}"
    }

    // A source may store its own list position as the number ("Chapter 320" stored as 322), so what a wordless
    // name shows is the identity, and the stored number only stands in for a name showing none. A name that states
    // no one chapter number keeps them all: "Chapter 3 (2)" is neither chapter 3 nor whatever is stored as 4, and
    // "Volume 3" is not chapter 3.
    private fun shownNumbers(name: String, volume: Double?): String? {
        val numbers = nameNumber.findAll(name).map { it.value.toDouble() }.distinct().toList()
        val volumeOnly = numbers.size == 1 && volume != null
        return numbers.joinToString(" ", prefix = if (volumeOnly) "v" else "").ifEmpty { null }
    }

    /** Marks a key built from title text rather than from a number, which is the identity that
     *  survives two sources counting differently. */
    private const val TITLE_KEY_PREFIX = "t:"

    private val labelWords = chapterWords + setOf("part", "pt", "vol", "volume", "book", "season", "s")
    private val nameNumber = Regex("""[0-9]+(\.[0-9]+)?""")
    private val foreignLabelWords = foreignChapterWords.mapTo(HashSet()) { it.foldDiacritics() }
    private val nonAlphanumeric = Regex("""[^\p{L}\p{M}\p{N}]+""")

    // Removed rather than turned into a space: one site writes "Courts" for "Court's", and the split
    // "court s" lost its "s" as a label word. Some sites put a double quote or a replacement character
    // where the apostrophe goes, or zero-width characters inside a word. Removed before the accent
    // fold, which would turn the acute accent sign into a space and a mark.
    // "[IMG]" is a plugin's mark on a chapter that is pictures, which read as a title every such chapter shares.
    private val elided = Regex("""['`\u00B4\u2018\u2019\u201C\u201D\uFFFD\p{Cf}]|\[IMG]""")

    internal fun elide(name: String): String = name.replace(elided, "")

    // Drops label words anywhere and only the LEADING chapter-number tokens; a number that follows a
    // title word is kept, so "Pleasureful Repeats 2" stays distinct from "Pleasureful Repeats" (else a
    // sequel-titled sibling chapter collides and gets deduped out of the unified list), while
    // "Chapter 1 - 0 Surviving Just to Die" and "0 Surviving Just to Die" still both reduce to
    // "surviving just to die". A word that also has a meaning ("cap", "v2") is a label only before the title.
    internal fun normalizedTitle(name: String): String {
        val out = mutableListOf<String>()
        var seenWord = false
        val words = elide(name).replace(eastAsianChapter, " $1 ").foldDiacritics().lowercase()
            .replace(nonAlphanumeric, " ")
        for (token in words.trim().split(' ')) {
            when {
                token.isEmpty() || token in labelWords -> {}
                token.all { it in '0'..'9' } -> if (seenWord) out.add(token)
                !seenWord && (token in foreignLabelWords || volumeNumberIn(token) != null) -> {}
                else -> {
                    out.add(token)
                    seenWord = true
                }
            }
        }
        return out.joinToString(" ")
    }
}
