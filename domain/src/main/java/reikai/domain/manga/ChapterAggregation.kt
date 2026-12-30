package reikai.domain.manga

import reikai.domain.chapter.ChapterCandidates
import reikai.domain.chapter.ChapterLanguage
import reikai.domain.chapter.CopyMark
import reikai.domain.chapter.chapterNumberKey
import reikai.domain.chapter.extraLabel
import reikai.domain.chapter.isMatchedByHand
import reikai.domain.merge.GroupRanking
import reikai.domain.merge.MergedChapterOrder
import reikai.domain.merge.MergedChapters
import reikai.domain.merge.stampedReadingOrder
import reikai.domain.merge.unstitchedChapters
import tachiyomi.domain.chapter.model.Chapter

/**
 * Pure cross-source chapter stitcher for merged manga groups. Trunk = the source with the most DISTINCT recognized
 * chapter numbers, not the most rows, so a source listing one chapter under many scanlators cannot win on row count;
 * the next sources in rank order fill its gaps, and only the trunk keeps unrecognized chapters. The key is the number
 * narrowed to [Float]: a source reports a 32-bit float where a parsed number is a double, so an exact double key
 * duplicates a chapter across sources. An extra counted beside the chapters ("Side Story 3" next to "Episode 3") is
 * keyed on what it counts too ([extrasCountedApart]).
 */
object ChapterAggregation {

    /**
     * The group's chapter list in reading order, plus which merged chapter every input chapter belongs
     * to, for the callers that have to count the group once rather than render it. Each returned
     * [Chapter] keeps its own [Chapter.mangaId], so a caller can read it from its origin source, and has
     * its `sourceOrder` restamped as its position in that order, the only index comparable across the
     * group.
     *
     * @param preferredSourceIds the global ranking, highest first. A listed source wins the trunk over
     *   distinct-count; unranked ones fall back to distinct-count among themselves.
     * @param gallerySourceMangaIds ids whose source treats each chapter as a standalone gallery. Their
     *   chapters bypass the number dedup, since every gallery source numbers its first chapter 1.
     * @param memberRanking a per-group override ranking members by position, which ignores
     *   [preferredSourceIds] so two members sharing a source still order distinctly.
     * @param marks the user's own word on which chapters are copies, by chapter id.
     * @return for 0 or 1 source, the input unchanged.
     */
    fun merge(
        chaptersBySource: Map<Long, List<Chapter>>,
        sourceIdByManga: Map<Long, Long> = emptyMap(),
        preferredSourceIds: List<Long> = emptyList(),
        gallerySourceMangaIds: Set<Long> = emptySet(),
        memberRanking: List<Long> = emptyList(),
        marks: Map<Long, CopyMark> = emptyMap(),
        sourceLanguages: Map<Long, ChapterLanguage> = emptyMap(),
    ): MergedChapters<Chapter> {
        if (chaptersBySource.size <= 1) {
            return unstitchedChapters(chaptersBySource.values.firstOrNull().orEmpty()) { it.id }
        }

        val ranked = ranking.walkOrder(chaptersBySource, sourceIdByManga, preferredSourceIds, memberRanking)

        val extras = extrasCountedApart(chaptersBySource)
        val candidates = ChapterCandidates(
            chaptersBySource.filterKeys { it !in gallerySourceMangaIds }.values.flatten(),
            { it.chapterNumber },
            { it.name },
            { sourceLanguages[it.mangaId]?.resolve(it.match) ?: it.match },
            { it.match.coverage },
            source = { it.mangaId },
        )
        val order = MergedChapterOrder<Chapter>(
            markOf = { marks[it.id] },
            candidates = candidates,
        ) { chapter ->
            // Null where nothing was recognized, which matches nothing, and for a gallery chapter, whose
            // number identifies nothing: a later source's chapter 1 would otherwise be taken for a copy
            // of the gallery's work.
            (
                chapter.match.coverage ?: extras[chapter.id]
                    ?: chapterNumberKey(candidates.numberOf(chapter) ?: chapter.chapterNumber)
                )
                .takeIf {
                    (chapter.isRecognizedNumber || chapter.match.coverage != null) &&
                        chapter.mangaId !in gallerySourceMangaIds
                }
        }
        ranked.forEachIndexed { index, source ->
            order.startSource(source.chapters)
            val isTrunk = index == 0
            val isGallery = source.memberId in gallerySourceMangaIds
            for (chapter in source.chapters) {
                // A gallery source's chapters are each a whole standalone gallery / version, and
                // every gallery source numbers its primary chapter 1, so cross-source number dedup
                // would drop one source's gallery. Keep every gallery chapter instead of collapsing.
                if (isGallery) {
                    order.place(chapter)
                    continue
                }
                if (!chapter.isRecognizedNumber && chapter.match.coverage == null) {
                    // Unrecognized numbers can't be matched, so keep only the trunk's and the ones marked by hand.
                    if (isTrunk || marks[chapter.id].isMatchedByHand) order.place(chapter)
                    continue
                }
                // One row per recognized number across the whole group, collapsing scanlator variants
                // and any number an earlier source already supplied. A covered number is not dropped
                // silently: it carries this source's place in the order forward.
                val existing = order.positionOf(chapter)
                if (existing >= 0) {
                    order.followTo(existing, chapter)
                    continue
                }
                order.place(chapter)
            }
        }
        val stitched = order.result()
        val merged = stampedReadingOrder(stitched.merged) { chapter, position -> chapter.copy(sourceOrder = position) }
        return MergedChapters(merged, stitched.units { it.id })
    }

    /** An extra's identity where its number is not a chapter's: what the name counts, and the number. */
    private data class Extra(val label: String, val number: Float)

    /**
     * The extras, by chapter id, whose number some source of the group also gives a chapter. That source shows the
     * two are counted apart; with no such source an extra keeps its plain number, which is how some sources write a
     * chapter others list plainly ("Extra.68.5" for 68.5).
     */
    private fun extrasCountedApart(chaptersBySource: Map<Long, List<Chapter>>): Map<Long, Extra> {
        val extras = HashMap<Long, Extra>()
        val countedApart = HashSet<Extra>()
        for (chapters in chaptersBySource.values) {
            val (labelled, plain) = chapters.filter { it.isRecognizedNumber }.partition { chapter ->
                val label = extraLabel(chapter.name, chapter.chapterNumber) ?: return@partition false
                extras[chapter.id] = Extra(label, chapterNumberKey(chapter.chapterNumber))
                true
            }
            if (labelled.isEmpty()) continue
            val plainNumbers = plain.mapTo(HashSet()) { chapterNumberKey(it.chapterNumber) }
            labelled.mapNotNullTo(countedApart) { extras[it.id]?.takeIf { extra -> extra.number in plainNumbers } }
        }
        return extras.filterValues { it in countedApart }
    }

    /** The stitch's ranking, counting distinct recognized numbers. */
    val ranking = GroupRanking<Chapter, Long> { recognizedChapterCount(it).toLong() }

    /** The count [ranking] orders a source by: its distinct recognized chapter numbers. */
    fun recognizedChapterCount(chapters: List<Chapter>): Int =
        distinctChapterNumberCount(chapters.filter { it.isRecognizedNumber }.map { it.chapterNumber })

    /** How many chapters [numbers] name, each narrowed to Float as the stitch keys them. */
    fun distinctChapterNumberCount(numbers: List<Double>): Int = numbers.distinctBy(::chapterNumberKey).size
}
