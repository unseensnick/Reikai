package reikai.domain.manga

import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import reikai.domain.chapter.ChapterMatch
import reikai.domain.chapter.CopyMark
import reikai.domain.merge.MergedChapters
import tachiyomi.domain.chapter.model.Chapter

class ChapterAggregationTest {

    @Test
    fun `unrelated titles cannot match just because the list inferred the same number`() {
        val first = chapter(1, 6.0).copy(name = "Epilogue")
        val other = chapter(2, 6.0).copy(name = "Illustrations")
        ChapterAggregation.merge(mapOf(1L to listOf(first), 2L to listOf(other))).chapters.size shouldBe 2
    }

    private var nextId = 1L

    @Test
    fun `a numbered subtitle cannot consume a bare chapter when its source lists two installments`() {
        val first = chapter(1, 512.0).copy(name = "Chapter 512: The Fight (1)")
        val second = chapter(1, 512.0).copy(name = "Chapter 512: The Fight (2)")
        val bare = chapter(2, 512.0).copy(name = "Chapter 512")
        val sources = mapOf(1L to listOf(first, second), 2L to listOf(bare))
        ChapterAggregation.merge(sources).chapters.size shouldBe 3
    }

    @ParameterizedTest
    @CsvSource(
        "Том 1. Глава 5,Глава 5,5",
        "[S2] Ep. 5 (ch. 85),Chapter 85,85",
        "Chapter 45: Bonus Stage,Chapter 45,45",
        "Chapter 45 A Special Day,Chapter 45,45",
        "Chapter 512 The Fight (2),Chapter 512,512",
        "Chapter 512: The Fight (2),Chapter 512,512",
    )
    fun `a single release can name its chapter in several ways`(title: String, bare: String, number: Double) {
        val sources = mapOf(
            1L to listOf(chapter(1, number).copy(name = title)),
            2L to listOf(chapter(2, number).copy(name = bare)),
        )
        ChapterAggregation.merge(sources).chapters.size shouldBe 1
    }

    @Test
    fun `words and dates in the subtitle do not split the chapter`() {
        for (title in listOf("Chapter 12: A Special Day", "Chapter 12 - 100 Days Later")) {
            val sources = mapOf(
                1L to listOf(chapter(1, 12.0).copy(name = title)),
                2L to listOf(chapter(2, 12.0).copy(name = "Chapter 12")),
            )
            ChapterAggregation.merge(sources).chapters.size shouldBe 1
        }
    }

    @Test
    fun `priority cannot attach a bare chapter to either of two numbered subtitles`() {
        val first = chapter(1, 512.0).copy(name = "Chapter 512: The Fight (1)")
        val second = chapter(2, 512.0).copy(name = "Chapter 512: The Fight (2)")
        assertThreeRows(first, second, chapter(3, 512.0))
    }

    @Test
    fun `an unknown folder cannot attach to either volume by source priority`() {
        val first = chapter(1, 5.0).copy(name = "01 - Ch. 5")
        val second = chapter(2, 5.0).copy(name = "02 - Ch. 5")
        val bare = chapter(3, 5.0)
        assertThreeRows(first, second, bare)
    }

    @Test
    fun `confirmed parts use their shared number for conflicts even when the sources count differently`() {
        val part = ChapterMatch(coverage = "5:5:1:2")
        val first = chapter(1, 5.1).copy(match = part.copy(volume = "1"))
        val second = chapter(2, 5.2).copy(match = part.copy(volume = "2"))
        val bare = chapter(3, 5.0).copy(match = part)
        assertThreeRows(first, second, bare)
        val other = chapter(2, -1.0).copy(match = part.copy(coverage = "5:5:2:2"))
        ChapterAggregation.merge(mapOf(1L to listOf(first), 2L to listOf(other))).chapters.size shouldBe 2
    }

    private fun assertThreeRows(vararg releases: Chapter) {
        val sources = releases.groupBy { it.mangaId }
        for (first in sources.keys) {
            val rest = sources.keys - first
            for (order in listOf(rest.toList(), rest.reversed())) {
                val ranking = listOf(first) + order
                ChapterAggregation.merge(sources, memberRanking = ranking).chapters.size shouldBe 3
            }
        }
    }

    private fun chapter(mangaId: Long, number: Double, scanlator: String? = null): Chapter =
        Chapter.create().copy(
            id = nextId++,
            mangaId = mangaId,
            chapterNumber = number,
            scanlator = scanlator,
            name = "Chapter $number",
        ).let { it.copy(url = "/$mangaId/$number/${scanlator.orEmpty()}/${it.id}") }

    private fun List<Chapter>.numbers(): List<Double> = map { it.chapterNumber }.sorted()

    @Test
    fun `trunk is the source with the most distinct numbers, not the most rows`() {
        // Source 1: 3 real chapters, each duplicated across two scanlators -> 6 rows, 3 distinct.
        val source1 = listOf(
            chapter(1L, 1.0, "A"),
            chapter(1L, 1.0, "B"),
            chapter(1L, 2.0, "A"),
            chapter(1L, 2.0, "B"),
            chapter(1L, 3.0, "A"),
            chapter(1L, 3.0, "B"),
        )
        // Source 2: 5 real chapters, single scanlator -> 5 rows, 5 distinct.
        val source2 = listOf(
            chapter(2L, 1.0),
            chapter(2L, 2.0),
            chapter(2L, 3.0),
            chapter(2L, 4.0),
            chapter(2L, 5.0),
        )

        val unified = ChapterAggregation.merge(mapOf(1L to source1, 2L to source2)).chapters

        // Source 2 wins the trunk despite source 1 having more rows; source 1 adds nothing new.
        unified.size shouldBe 5
        unified.map { it.mangaId }.distinct() shouldBe listOf(2L)
        unified.numbers() shouldBe listOf(1.0, 2.0, 3.0, 4.0, 5.0)
    }

    @Test
    fun `gap-fills numbers the trunk is missing from other sources`() {
        val trunk = listOf(chapter(1L, 1.0), chapter(1L, 2.0), chapter(1L, 3.0), chapter(1L, 4.0), chapter(1L, 5.0))
        val other = listOf(chapter(2L, 4.0), chapter(2L, 5.0), chapter(2L, 6.0), chapter(2L, 7.0))

        val unified = ChapterAggregation.merge(mapOf(1L to trunk, 2L to other)).chapters

        unified.numbers() shouldBe listOf(1.0, 2.0, 3.0, 4.0, 5.0, 6.0, 7.0)
        // Trunk owns 1..5; only the missing 6 and 7 are borrowed from source 2.
        unified.first { it.chapterNumber == 5.0 }.mangaId shouldBe 1L
        unified.first { it.chapterNumber == 6.0 }.mangaId shouldBe 2L
        unified.first { it.chapterNumber == 7.0 }.mangaId shouldBe 2L
    }

    @Test
    fun `collapses scanlator duplicates when gap-filling`() {
        val trunk = listOf(chapter(1L, 1.0), chapter(1L, 2.0))
        // Number 3 appears twice (two scanlators) in the gap-filled source.
        val other = listOf(chapter(2L, 3.0, "A"), chapter(2L, 3.0, "B"), chapter(2L, 4.0))

        val unified = ChapterAggregation.merge(mapOf(1L to trunk, 2L to other)).chapters

        unified.count { it.chapterNumber == 3.0 } shouldBe 1
        unified.numbers() shouldBe listOf(1.0, 2.0, 3.0, 4.0)
    }

    @Test
    fun `collapses the trunk's own scanlator variants to one row per number`() {
        val trunk = listOf(chapter(1L, 1.0, "A"), chapter(1L, 1.0, "B"), chapter(1L, 2.0))
        val other = listOf(chapter(2L, 1.0), chapter(2L, 2.0))

        val unified = ChapterAggregation.merge(mapOf(1L to trunk, 2L to other)).chapters

        unified.count { it.chapterNumber == 1.0 } shouldBe 1
        unified.numbers() shouldBe listOf(1.0, 2.0)
        unified.map { it.mangaId }.distinct() shouldBe listOf(1L)
    }

    @Test
    fun `drops sibling chapters with an unrecognized number`() {
        val trunk = listOf(chapter(1L, 1.0), chapter(1L, 2.0))
        val other = listOf(chapter(2L, -1.0), chapter(2L, 3.0))

        val unified = ChapterAggregation.merge(mapOf(1L to trunk, 2L to other)).chapters

        // The unrecognized (-1) sibling chapter can't be matched by number, so it's dropped; 3 fills.
        unified.numbers() shouldBe listOf(1.0, 2.0, 3.0)
    }

    @Test
    fun `collapses the same number stored as a float in one source and a double in another`() {
        // The source API stores chapter_number as a 32-bit float, so a source that reports a number
        // hands back 1.1f (widened: 1.10000002384...), while ChapterRecognition yields the exact
        // double 1.1. These differ by ~2.4e-8 and must still dedup to one row.
        val floatOrigin = listOf(chapter(1L, 1.0), chapter(1L, 1.1f.toDouble()), chapter(1L, 1.2f.toDouble()))
        val doubleOrigin = listOf(chapter(2L, 1.0), chapter(2L, 1.1), chapter(2L, 1.2))

        val unified = ChapterAggregation.merge(mapOf(1L to floatOrigin, 2L to doubleOrigin)).chapters

        // One row per logical number despite the float/double representation gap.
        unified.size shouldBe 3
        unified.map { it.chapterNumber.toFloat() }.sorted() shouldBe listOf(1.0f, 1.1f, 1.2f)
    }

    @Test
    fun `keeps genuinely distinct sub-chapters that a coarse round would merge`() {
        // A 0.005-offset source must not collapse 1.005 into 1.0; float narrowing keeps them apart.
        val trunk = listOf(chapter(1L, 1.0), chapter(1L, 2.0))
        val offset = listOf(chapter(2L, 1.005), chapter(2L, 1.1))

        val unified = ChapterAggregation.merge(mapOf(1L to trunk, 2L to offset)).chapters

        unified.numbers() shouldBe listOf(1.0, 1.005, 1.1, 2.0)
    }

    @Test
    fun `single source returns its chapters unchanged`() {
        val only = listOf(chapter(1L, 1.0, "A"), chapter(1L, 1.0, "B"), chapter(1L, -1.0))

        val unified = ChapterAggregation.merge(mapOf(1L to only)).chapters

        unified shouldBe only
    }

    @Test
    fun `empty input returns empty`() {
        ChapterAggregation.merge(emptyMap()).chapters shouldBe emptyList()
    }

    @Test
    fun `a preferred source becomes the trunk even with fewer distinct numbers`() {
        // Source 1 has more distinct numbers, but source 2's source id is preferred.
        val source1 = listOf(chapter(1L, 1.0), chapter(1L, 2.0), chapter(1L, 3.0), chapter(1L, 4.0), chapter(1L, 5.0))
        val source2 = listOf(chapter(2L, 1.0), chapter(2L, 2.0), chapter(2L, 3.0))

        val unified = ChapterAggregation.merge(
            chaptersBySource = mapOf(1L to source1, 2L to source2),
            sourceIdByManga = mapOf(1L to 100L, 2L to 200L),
            preferredSourceIds = listOf(200L),
        ).chapters

        // Source 2 wins the trunk (1..3); source 1 only gap-fills 4 and 5.
        unified.numbers() shouldBe listOf(1.0, 2.0, 3.0, 4.0, 5.0)
        unified.first { it.chapterNumber == 1.0 }.mangaId shouldBe 2L
        unified.first { it.chapterNumber == 4.0 }.mangaId shouldBe 1L
    }

    @Test
    fun `gallery sources are kept whole and never collapsed across sources by number`() {
        // Two gallery sources of the same one-shot. Each numbers its primary chapter 1; the first also
        // lists older versions 2 and 3. Without the exemption they'd collide on 1 and one source drops.
        val galleryA = listOf(chapter(1L, 1.0), chapter(1L, 2.0), chapter(1L, 3.0))
        val galleryB = listOf(chapter(2L, 1.0))

        val unified = ChapterAggregation.merge(
            chaptersBySource = mapOf(1L to galleryA, 2L to galleryB),
            gallerySourceMangaIds = setOf(1L, 2L),
        ).chapters

        // Every gallery chapter survives: A's 3 plus B's 1, including both number-1 rows.
        unified.size shouldBe 4
        unified.count { it.chapterNumber == 1.0 } shouldBe 2
        unified.map { it.mangaId }.toSet() shouldBe setOf(1L, 2L)
    }

    @Test
    fun `without the gallery exemption same-numbered galleries still collapse`() {
        // The pre-fix behavior: serial-manga dedup drops the second source's number-1 gallery.
        val galleryA = listOf(chapter(1L, 1.0), chapter(1L, 2.0), chapter(1L, 3.0))
        val galleryB = listOf(chapter(2L, 1.0))

        val unified = ChapterAggregation.merge(mapOf(1L to galleryA, 2L to galleryB)).chapters

        unified.size shouldBe 3
        unified.count { it.chapterNumber == 1.0 } shouldBe 1
    }

    @Test
    fun `a regular source ranked after a gallery source keeps its own chapter one`() {
        // The gallery's work is numbered 1 like every gallery's first, which identifies nothing, so
        // the regular source's chapter 1 is not a copy of it.
        val gallery = listOf(chapter(1L, 1.0))
        val regular = listOf(chapter(2L, 3.0), chapter(2L, 2.0), chapter(2L, 1.0))

        val unified = ChapterAggregation.merge(
            chaptersBySource = mapOf(1L to gallery, 2L to regular),
            gallerySourceMangaIds = setOf(1L),
            memberRanking = listOf(1L, 2L),
        ).chapters

        unified.map { it.id } shouldContain regular[2].id
    }

    @Test
    fun `member ranking overrides the preferred-source list`() {
        val source1 = listOf(chapter(1L, 1.0), chapter(1L, 2.0), chapter(1L, 3.0))
        val source2 = listOf(chapter(2L, 1.0), chapter(2L, 2.0))

        val unified = ChapterAggregation.merge(
            chaptersBySource = mapOf(1L to source1, 2L to source2),
            sourceIdByManga = mapOf(1L to 100L, 2L to 200L),
            preferredSourceIds = listOf(100L), // would rank member 1 first
            memberRanking = listOf(2L, 1L), // but the per-group override wins
        ).chapters

        // Member 2 leads despite the preferred list favoring member 1's source.
        unified.first { it.chapterNumber == 1.0 }.mangaId shouldBe 2L
    }

    @Test
    fun `a chapter only the other source has lands between its neighbours`() {
        // The output is a reading order, not a pool the caller sorts: a gap-filled chapter has to sit
        // where it belongs, because no key it carries is comparable across sources.
        val trunk = listOf(chapter(1L, 1.0), chapter(1L, 3.0))
        val other = listOf(chapter(2L, 1.0), chapter(2L, 2.0), chapter(2L, 3.0))

        val unified = ChapterAggregation.merge(mapOf(1L to trunk, 2L to other)).chapters

        unified.map { it.chapterNumber } shouldBe listOf(1.0, 2.0, 3.0)
        unified.map { it.sourceOrder } shouldBe listOf(0L, 1L, 2L)
    }

    private fun named(mangaId: Long, number: Double, name: String) = chapter(mangaId, number).copy(name = name)

    private fun merged(vararg sources: List<Chapter>, marks: Map<Chapter, CopyMark> = emptyMap()) =
        ChapterAggregation.merge(
            sources.associateBy { it.first().mangaId },
            memberRanking = sources.map { it.first().mangaId },
            marks = marks.mapKeys { it.key.id },
        )

    /** The names that share each row, in list order. */
    private fun MergedChapters<Chapter>.rows(vararg sources: List<Chapter>): List<List<String>> {
        val names = sources.flatMap { it }.associate { it.id to it.name }
        return units.groupBy { it.unit }.toSortedMap().values
            .map { copies -> copies.sortedBy { it.copyOrder }.map { names.getValue(it.chapterId) } }
    }

    @Test
    fun `a hand join wins even when too many copies share the number`() {
        val first = List(128) { chapter(1L, 5.0) }
        val other = listOf(chapter(2L, 5.0))
        val same = CopyMark.Group(1L)
        val result = merged(first, other, marks = mapOf(first.last() to same, other.single() to same))

        result.chapters.size shouldBe 128
        result.units.size shouldBe 129
        result.units.filter { it.chapterId in setOf(first.last().id, other.single().id) }
            .map { it.unit }.distinct().size shouldBe 1
    }

    @Test
    fun `a side story counted beside the chapters has its own row`() {
        val trunk = listOf(chapter(1L, 1.0), chapter(1L, 2.0))
        val other = listOf(chapter(2L, 1.0), chapter(2L, 2.0), named(2L, 1.0, "Side Story 1"))

        merged(trunk, other).chapters.map { it.name } shouldBe listOf("Chapter 1.0", "Chapter 2.0", "Side Story 1")
    }

    @Test
    fun `the same side story in two sources is one row`() {
        val first = listOf(chapter(1L, 1.0), named(1L, 1.0, "Side Story 1"))
        val second = listOf(chapter(2L, 1.0), named(2L, 1.0, "[Side Story] Episode 1"))

        merged(first, second).rows(first, second) shouldBe
            listOf(listOf("Chapter 1.0", "Chapter 1.0"), listOf("Side Story 1", "[Side Story] Episode 1"))
    }

    /** One source proves the count is separate, so another listing only the side story is not chapter 1. */
    @Test
    fun `a source listing only the side story does not take the chapter's row`() {
        val first = listOf(chapter(1L, 1.0), named(1L, 1.0, "Side Story 1"))
        val second = listOf(named(2L, 1.0, "Side Story 1"), chapter(2L, 2.0))

        merged(first, second).chapters.map { it.name } shouldBe listOf("Chapter 1.0", "Side Story 1", "Chapter 2.0")
    }

    /** Some sources label a chapter others list plainly, so the label alone tells nothing apart. */
    @Test
    fun `an extra no source counts beside a chapter keeps its plain number`() {
        val trunk = listOf(chapter(1L, 68.0), chapter(1L, 68.5))
        val other = listOf(chapter(2L, 68.0), named(2L, 68.5, "Extra.68.5"))

        merged(trunk, other).rows(trunk, other) shouldBe
            listOf(listOf("Chapter 68.0", "Chapter 68.0"), listOf("Chapter 68.5", "Extra.68.5"))
    }

    @Test
    fun `a chapter whose title mentions a side story is still that chapter`() {
        val trunk = listOf(chapter(1L, 69.0), chapter(1L, 70.0))
        val other = listOf(chapter(2L, 70.0), named(2L, 70.0, "Ch.70 - Side Story 1"))

        merged(trunk, other).chapters.size shouldBe 2
    }

    /** The library counts from SQL, where a source's float 1.1 and a parsed 1.1 are two REAL values. */
    @Test
    fun `a float and a double of one chapter number count once`() {
        ChapterAggregation.distinctChapterNumberCount(listOf(1.1f.toDouble(), 1.1, 2.0)) shouldBe 2
    }

    @Test
    fun `a chapter kept separate gets a row of its own and leaves its neighbours paired`() {
        val trunk = listOf(chapter(1L, 1.0), chapter(1L, 2.0), chapter(1L, 3.0))
        val other = listOf(chapter(2L, 1.0), named(2L, 2.0, "Another 2"), chapter(2L, 3.0))

        merged(trunk, other, marks = mapOf(other[1] to CopyMark.KeepSeparate)).rows(trunk, other) shouldBe listOf(
            listOf("Chapter 1.0", "Chapter 1.0"),
            listOf("Another 2"),
            listOf("Chapter 2.0"),
            listOf("Chapter 3.0", "Chapter 3.0"),
        )
    }

    /** The user joins what the numbers keep apart, as a source's 535.1 with another's 535. */
    @Test
    fun `chapters marked the same share a row whatever their numbers`() {
        val trunk = listOf(chapter(1L, 1.0), chapter(1L, 2.0))
        val other = listOf(chapter(2L, 1.0), chapter(2L, 2.5))
        val same = CopyMark.Group(1L)

        merged(trunk, other, marks = mapOf(trunk[1] to same, other[1] to same)).rows(trunk, other) shouldBe
            listOf(listOf("Chapter 1.0", "Chapter 1.0"), listOf("Chapter 2.0", "Chapter 2.5"))
    }

    @Test
    fun `two chapters of one source marked the same share a row`() {
        val trunk = listOf(chapter(1L, 1.0), chapter(1L, 2.1), chapter(1L, 2.2))
        val other = listOf(chapter(2L, 1.0))
        val same = CopyMark.Group(1L)

        merged(trunk, other, marks = mapOf(trunk[1] to same, trunk[2] to same)).rows(trunk, other) shouldBe
            listOf(listOf("Chapter 1.0", "Chapter 1.0"), listOf("Chapter 2.1", "Chapter 2.2"))
    }

    /** Or the source whose number wrongly matched them would fold in again. */
    @Test
    fun `chapters joined after being kept separate match no third source`() {
        val trunk = listOf(chapter(1L, 1.0))
        val second = listOf(chapter(2L, 1.0))
        val third = listOf(named(3L, 1.0, "Third"))
        val same = CopyMark.Group(5L, isApart = true)

        merged(trunk, second, third, marks = mapOf(trunk[0] to same, second[0] to same))
            .rows(trunk, second, third).map { it.size }.sorted() shouldBe listOf(1, 2)
    }

    /** Only the one the user split off may match nothing else; its partner's other copies stay with it. */
    @Test
    fun `joining a kept-separate chapter leaves the other one's own copies on its row`() {
        val trunk = listOf(chapter(1L, 1.0), chapter(1L, 2.0))
        val second = listOf(named(2L, 1.0, "Split"), chapter(2L, 3.0))
        val third = listOf(named(3L, 2.0, "Third"))
        val marks = mapOf(second[0] to CopyMark.Group(5L, isApart = true), trunk[1] to CopyMark.Group(5L))

        merged(trunk, second, third, marks = marks).rows(trunk, second, third).map { it.toSet() }.toSet() shouldBe
            setOf(setOf("Chapter 1.0"), setOf("Chapter 2.0", "Split", "Third"), setOf("Chapter 3.0"))
    }

    /** The third source's 5.5 was never marked, but it is the 5.5 the user joined to 5. */
    @Test
    fun `a copy the user never marked follows the joined chapter it matches`() {
        val trunk = listOf(chapter(1L, 5.0))
        val second = listOf(chapter(2L, 5.0), chapter(2L, 5.5))
        val third = listOf(named(3L, 5.5, "Third"))
        val same = CopyMark.Group(5L)

        merged(
            trunk,
            second,
            third,
            marks = second.associateWith {
                same
            },
        ).rows(trunk, second, third).map { it.size } shouldBe
            listOf(4)
    }

    /** The other source counts two ahead, so the user joined its 12 to the 10, before the trunk had a 12 of its own. */
    @Test
    fun `a chapter joined to another source's takes no chapter of its own number along`() {
        val trunk = listOf(chapter(1L, 12.0), chapter(1L, 11.0), chapter(1L, 10.0))
        val other = listOf(named(2L, 12.0, "Joined"))
        val same = CopyMark.Group(5L)

        merged(trunk, other, marks = mapOf(trunk[2] to same, other[0] to same)).rows(trunk, other) shouldBe
            listOf(listOf("Chapter 12.0"), listOf("Chapter 11.0"), listOf("Chapter 10.0", "Joined"))
    }

    /** The last two sources' 12 is the real one, released after the second's 12 was joined to the 10. */
    @Test
    fun `a chapter numbered like a joined one of another source is not hidden with it`() {
        val trunk = listOf(chapter(1L, 11.0), chapter(1L, 10.0))
        val second = listOf(named(2L, 12.0, "Joined"))
        val third = listOf(named(3L, 12.0, "Third 12"), named(3L, 11.0, "Third 11"))
        val fourth = listOf(named(4L, 12.0, "Fourth 12"))
        val same = CopyMark.Group(5L)

        merged(trunk, second, third, fourth, marks = mapOf(trunk[1] to same, second[0] to same))
            .rows(trunk, second, third, fourth).toSet() shouldBe setOf(
            listOf("Chapter 11.0", "Third 11"),
            listOf("Chapter 10.0", "Joined"),
            listOf("Third 12", "Fourth 12"),
        )
    }

    /** Each is the copy of a different trunk chapter by its number, and the user joined neither of those. */
    @Test
    fun `joining two chapters of one source hides neither chapter they match`() {
        val trunk = listOf(chapter(1L, 6.0), chapter(1L, 5.0))
        val other = listOf(named(2L, 6.0, "Six"), named(2L, 5.0, "Five"))

        merged(trunk, other, marks = other.associateWith { CopyMark.Group(5L) }).rows(trunk, other) shouldBe
            listOf(listOf("Chapter 6.0", "Six", "Five"), listOf("Chapter 5.0"))
    }

    /** The 5.5 has a row of its own, which may go to one of the trunk's two chapters but not make them one. */
    @Test
    fun `joining three chapters of one source hides neither trunk chapter two of them match`() {
        val trunk = listOf(chapter(1L, 6.0), chapter(1L, 5.0))
        val other = listOf(named(2L, 6.0, "Six"), named(2L, 5.5, "Half"), named(2L, 5.0, "Five"))

        merged(trunk, other, marks = other.associateWith { CopyMark.Group(5L) }).rows(trunk, other)
            .map { it.toSet() } shouldBe listOf(setOf("Chapter 6.0", "Six", "Half", "Five"), setOf("Chapter 5.0"))
    }

    /** Its number names nothing, and it would leave the list if the mark did not give it a row. */
    @Test
    fun `an unnumbered chapter kept separate keeps a row`() {
        val trunk = listOf(chapter(1L, 1.0))
        val other = listOf(chapter(2L, 1.0), named(2L, -1.0, "Notice"))

        merged(trunk, other, marks = mapOf(other[1] to CopyMark.KeepSeparate)).rows(trunk, other).toSet() shouldBe
            setOf(listOf("Chapter 1.0", "Chapter 1.0"), listOf("Notice"))
    }

    /** Listed first, the half would take a row of its own and leave the trunk's chapter unread beside it. */
    @Test
    fun `a group lands on the row a later member of it matches`() {
        val trunk = listOf(chapter(1L, 3.0), chapter(1L, 2.0))
        val other = listOf(chapter(2L, 2.5), chapter(2L, 2.0))
        val same = CopyMark.Group(5L)

        merged(trunk, other, marks = other.associateWith { same }).rows(trunk, other).toSet() shouldBe
            setOf(listOf("Chapter 3.0"), listOf("Chapter 2.0", "Chapter 2.5", "Chapter 2.0"))
    }

    /** What a mark made before merged lists read them meant: a chapter of its own beside its own source's others. */
    @Test
    fun `an older Never skip splits its own source's repeat but still matches another source`() {
        val trunk = listOf(chapter(1L, 1.0))
        val other = listOf(chapter(2L, 1.0), named(2L, 1.0, "Again"))

        merged(trunk, other, marks = mapOf(other[0] to CopyMark.NeverSkip)).rows(trunk, other)
            .sortedBy { it.size } shouldBe listOf(listOf("Again"), listOf("Chapter 1.0", "Chapter 1.0"))
    }

    /** Real sources list one scanlator's whole run after another's, so a repeat starts the walk over there. */
    @Test
    fun `a chapter only a second scanlator's run has lands between its neighbours`() {
        val trunk = listOf(4.0, 3.0, 1.0, 4.0, 3.0, 2.0, 1.0).map { chapter(1L, it) }

        merged(trunk, listOf(chapter(2L, 4.0))).chapters.map { it.chapterNumber } shouldBe listOf(4.0, 3.0, 2.0, 1.0)
    }

    @Test
    fun `a second season only one source has stays in the list`() {
        val both = listOf("Episode 1" to 1.0, "Episode 2" to 2.0, "[S2] Episode 1" to 1.0, "[S2] Episode 2" to 2.0)
        val sources = mapOf(
            1L to both.take(2).map { (name, number) -> chapter(1, number).copy(name = name) },
            2L to both.map { (name, number) -> chapter(2, number).copy(name = name) },
        )
        for (ranking in listOf(listOf(1L, 2L), listOf(2L, 1L))) {
            ChapterAggregation.merge(sources, memberRanking = ranking).chapters.map { it.name }.toSet() shouldBe
                both.map { it.first }.toSet()
        }
    }

    @Test
    fun `one name is one chapter whether or not its source read the part as a decimal`() {
        val name = "Vol.28 Ch.278 - The Final Chapter, Part 2"
        val sources = mapOf(
            1L to listOf(chapter(1, 278.2).copy(name = name)),
            2L to listOf(chapter(2, 278.0).copy(name = name)),
        )
        ChapterAggregation.merge(sources).chapters.size shouldBe 1
    }
}
