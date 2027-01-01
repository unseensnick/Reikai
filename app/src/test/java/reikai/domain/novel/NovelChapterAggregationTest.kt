package reikai.domain.novel

import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import reikai.domain.chapter.CopyMark
import reikai.domain.merge.flaggedOnAnotherSource
import reikai.domain.novel.model.NovelChapter
import kotlin.time.Instant

class NovelChapterAggregationTest {

    private var nextId = 1L

    @Test
    fun `a numbered subtitle cannot consume a bare chapter when its source lists two installments`() {
        val first = chapter(1, 512.0).copy(name = "Chapter 512: The Fight (1)")
        val second = chapter(1, 512.0).copy(name = "Chapter 512: The Fight (2)")
        val bare = chapter(2, 512.0).copy(name = "Chapter 512")
        val sources = mapOf(1L to listOf(first, second), 2L to listOf(bare))
        NovelChapterAggregation.merge(sources).chapters.size shouldBe 3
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
        NovelChapterAggregation.merge(sources).chapters.size shouldBe 1
    }

    @Test
    fun `words and dates in the subtitle do not split the chapter`() {
        for (title in listOf("Chapter 12: A Special Day", "Chapter 12 - 100 Days Later")) {
            val sources = mapOf(
                1L to listOf(chapter(1, 12.0).copy(name = title)),
                2L to listOf(chapter(2, 12.0).copy(name = "Chapter 12")),
            )
            NovelChapterAggregation.merge(sources).chapters.size shouldBe 1
        }
    }

    @Test
    fun `repeating the chapter number cannot choose between two volumes`() {
        val sources = mapOf(
            1L to listOf(chapter(1, 5.0, "Vol 2 Chapter 5")),
            2L to listOf(chapter(2, 5.0, "Vol 5 Chapter 5")),
            3L to listOf(chapter(3, 5.0, "5 Chapter 5")),
        )
        for (priority in sources.keys) {
            val ranking = listOf(priority) + (sources.keys - priority)
            NovelChapterAggregation.merge(sources, memberRanking = ranking).chapters.size shouldBe 3
        }
    }

    private fun chapter(
        novelId: Long,
        number: Double,
        title: String = "",
        read: Boolean = false,
    ): NovelChapter =
        NovelChapter(
            id = nextId++,
            novelId = novelId,
            url = "/$novelId/$number/$nextId",
            // A descriptive title exercises the title-based match key; a blank one ("Chapter N")
            // normalizes to empty and falls back to the recognized number.
            name = title.ifBlank { "Chapter $number" },
            read = read,
            bookmark = false,
            lastTextProgress = 0,
            chapterNumber = number,
            sourceOrder = nextId,
            dateFetch = Instant.fromEpochMilliseconds(0L),
            dateUpload = null,
            page = "",
        )

    private fun List<NovelChapter>.numbers(): List<Double> = map { it.chapterNumber }.sorted()

    @Test
    fun `identical labels keep each release's own correction`() {
        val first = chapter(1, 7.0, "Chapter 7")
        val other = chapter(2, 7.0, "Chapter 7")
        val sources = mapOf(1L to listOf(first), 2L to listOf(other))
        for (preferred in sources.keys) {
            val result = NovelChapterAggregation.merge(
                sources,
                memberRanking = listOf(preferred) + (sources.keys - preferred),
                corrections = mapOf(other.id to 9.0),
            )
            result.chapters.map { it.id }.toSet() shouldBe setOf(first.id, other.id)
        }
    }

    @Test
    fun `trunk is the source with the most chapters`() {
        val source1 = listOf(chapter(1L, 1.0), chapter(1L, 2.0), chapter(1L, 3.0))
        val source2 = listOf(chapter(2L, 1.0), chapter(2L, 2.0), chapter(2L, 3.0), chapter(2L, 4.0), chapter(2L, 5.0))

        val unified = NovelChapterAggregation.merge(mapOf(1L to source1, 2L to source2)).chapters

        unified.size shouldBe 5
        unified.map { it.novelId }.distinct() shouldBe listOf(2L)
        unified.numbers() shouldBe listOf(1.0, 2.0, 3.0, 4.0, 5.0)
    }

    @Test
    fun `gap-fills numbers the trunk is missing from other sources`() {
        val trunk = listOf(chapter(1L, 1.0), chapter(1L, 2.0), chapter(1L, 3.0), chapter(1L, 4.0), chapter(1L, 5.0))
        val other = listOf(chapter(2L, 4.0), chapter(2L, 5.0), chapter(2L, 6.0), chapter(2L, 7.0))

        val unified = NovelChapterAggregation.merge(mapOf(1L to trunk, 2L to other)).chapters

        unified.numbers() shouldBe listOf(1.0, 2.0, 3.0, 4.0, 5.0, 6.0, 7.0)
        unified.first { it.chapterNumber == 5.0 }.novelId shouldBe 1L
        unified.first { it.chapterNumber == 6.0 }.novelId shouldBe 2L
        unified.first { it.chapterNumber == 7.0 }.novelId shouldBe 2L
    }

    @Test
    fun `collapses duplicate numbers when gap-filling`() {
        val trunk = listOf(chapter(1L, 1.0), chapter(1L, 2.0), chapter(1L, 3.0))
        val other = listOf(chapter(2L, 3.0), chapter(2L, 3.0), chapter(2L, 4.0))

        val unified = NovelChapterAggregation.merge(mapOf(1L to trunk, 2L to other)).chapters

        unified.count { it.chapterNumber == 3.0 } shouldBe 1
        unified.numbers() shouldBe listOf(1.0, 2.0, 3.0, 4.0)
    }

    @Test
    fun `drops sibling chapters with an unrecognized number`() {
        val trunk = listOf(chapter(1L, 1.0), chapter(1L, 2.0))
        // A negative number is the recognizer finding none, so it can't be matched across sources.
        val other = listOf(chapter(2L, -1.0), chapter(2L, 3.0))

        val unified = NovelChapterAggregation.merge(mapOf(1L to trunk, 2L to other)).chapters

        unified.numbers() shouldBe listOf(1.0, 2.0, 3.0)
    }

    @Test
    fun `keeps a sibling's untitled chapter 0, which is a recognized number`() {
        val trunk = listOf(chapter(1L, 1.0), chapter(1L, 2.0), chapter(1L, 3.0))
        val other = listOf(chapter(2L, 0.0), chapter(2L, 1.0))

        val unified = NovelChapterAggregation.merge(mapOf(1L to trunk, 2L to other)).chapters

        unified.numbers() shouldBe listOf(0.0, 1.0, 2.0, 3.0)
    }

    // Cross-source read carry-over against the units this novel stitch produces, which is what every
    // surface reads. The rule itself is flaggedOnAnotherSource, pinned once for both types by StoredStitchTest.

    private fun readInOtherSources(byNovel: Map<Long, List<NovelChapter>>): Set<Long> {
        val merged = NovelChapterAggregation.merge(byNovel)
        return flaggedOnAnotherSource(byNovel.values.flatten(), merged.chapters, merged.units, { it.id }, { it.read })
    }

    @Test
    fun `a chapter read on another source is reported as read for the group`() {
        val trunk = listOf(chapter(1L, 1.0, "Terminal"))
        val other = listOf(chapter(2L, 1.0, "Terminal", read = true))
        val byNovel = mapOf(1L to trunk, 2L to other)

        val result = readInOtherSources(byNovel)

        result shouldBe setOf(trunk.single().id)
    }

    @Test
    fun `a chapter nobody has read is not reported`() {
        val byNovel = mapOf(1L to listOf(chapter(1L, 1.0, "Terminal")), 2L to listOf(chapter(2L, 1.0, "Terminal")))

        val result = readInOtherSources(byNovel)

        result shouldBe emptySet()
    }

    @Test
    fun `an unmerged novel reports nothing, even where two of its own rows match`() {
        // One source can hold two rows with the same title. Reading one is not reading the other, and
        // only another SOURCE having read it counts.
        val byNovel = mapOf(
            1L to listOf(
                chapter(1L, 1.0, "Terminal", read = true),
                chapter(1L, 1.0, "Terminal"),
            ),
        )

        val result = readInOtherSources(byNovel)

        result shouldBe emptySet()
    }

    @Test
    fun `a different chapter read on another source is not reported`() {
        val trunk = listOf(chapter(1L, 1.0, "Terminal"))
        val other = listOf(chapter(2L, 2.0, "New Arc", read = true))
        val byNovel = mapOf(1L to trunk, 2L to other)

        val result = readInOtherSources(byNovel)

        result shouldBe emptySet()
    }

    @Test
    fun `matches chapters across sources by title when numbers disagree`() {
        // Same chapters, off-by-one numbering across sources, but identical title text.
        val source1 = listOf(chapter(1L, 1.0, "Surviving Just To Die"), chapter(1L, 2.0, "Terminal"))
        val source2 = listOf(
            chapter(2L, 0.0, "surviving just to die"),
            chapter(2L, 1.0, "Terminal"),
            chapter(2L, 2.0, "New Arc"),
        )

        val unified = NovelChapterAggregation.merge(mapOf(1L to source1, 2L to source2)).chapters

        // 3 distinct chapters by title; the disagreeing numbers don't create duplicates.
        unified.size shouldBe 3
        unified.map { it.name.lowercase() }.toSet() shouldBe setOf("surviving just to die", "terminal", "new arc")
    }

    @Test
    fun `title match ignores a leading chapter label and number`() {
        val source1 = listOf(chapter(1L, 1.0, "Chapter 1 - 0 Surviving Just To Die"))
        val source2 = listOf(chapter(2L, 5.0, "0 Surviving Just to Die"))

        val unified = NovelChapterAggregation.merge(mapOf(1L to source1, 2L to source2)).chapters

        // Both normalize to "surviving just to die", so they collapse to one row.
        unified.size shouldBe 1
    }

    @Test
    fun `keeps every trunk chapter even when two share a title`() {
        // The novel stitch collapses no source's own rows, so two distinct trunk chapters with the same
        // title text must both survive (the bug was collapsing the trunk against itself).
        val trunk = listOf(
            chapter(1L, 1.0, "Interlude"),
            chapter(1L, 2.0, "Story"),
            chapter(1L, 3.0, "Interlude"),
        )
        val other = listOf(chapter(2L, 1.0, "Interlude"))

        val unified = NovelChapterAggregation.merge(mapOf(1L to trunk, 2L to other)).chapters

        // All 3 trunk chapters kept; the sibling "Interlude" repeats a key, so it's dropped.
        unified.size shouldBe 3
        unified.map { it.novelId }.distinct() shouldBe listOf(1L)
        unified.count { it.name == "Interlude" } shouldBe 2
    }

    @Test
    fun `keeps a sibling sequel chapter that differs only by a trailing number`() {
        // "Pleasureful Repeats 2" must stay distinct from "Pleasureful Repeats": the trailing number is
        // part of the title, so a sibling's sequel chapter must survive gap-fill, not be deduped out (the
        // bug that showed the chapter present per-source but "missing" in the unified view).
        val trunk = listOf(
            chapter(1L, 1.0, "Pleasureful Repeats"),
            chapter(1L, 2.0, "Missing Book"),
            chapter(1L, 3.0, "Trouble Itself"),
        )
        val other = listOf(chapter(2L, 1.0, "Pleasureful Repeats"), chapter(2L, 1.5, "Pleasureful Repeats 2"))

        val unified = NovelChapterAggregation.merge(mapOf(1L to trunk, 2L to other)).chapters

        // The sibling's "Pleasureful Repeats" repeats the trunk's key and drops; "Pleasureful Repeats 2"
        // keys distinctly and is gap-filled in.
        unified.map { it.name }.toSet() shouldBe
            setOf("Pleasureful Repeats", "Missing Book", "Trouble Itself", "Pleasureful Repeats 2")
        unified.size shouldBe 4
    }

    @Test
    fun `unnumbered novels show the fullest source's full list unchanged`() {
        // Both sources leave every chapter unnumbered (-1.0 once a sync finds no number), the common
        // lnreader case. There's no cross-source key, so the unified view is just the fullest source.
        val small = listOf(chapter(1L, -1.0), chapter(1L, -1.0), chapter(1L, -1.0))
        val big = listOf(chapter(2L, -1.0), chapter(2L, -1.0), chapter(2L, -1.0), chapter(2L, -1.0), chapter(2L, -1.0))

        val unified = NovelChapterAggregation.merge(mapOf(1L to small, 2L to big)).chapters

        unified shouldBe big
        unified.map { it.novelId }.distinct() shouldBe listOf(2L)
    }

    @Test
    fun `single source returns its chapters unchanged`() {
        val only = listOf(chapter(1L, 1.0), chapter(1L, 2.0), chapter(1L, 0.0))

        val unified = NovelChapterAggregation.merge(mapOf(1L to only)).chapters

        unified shouldBe only
    }

    @Test
    fun `empty input returns empty`() {
        NovelChapterAggregation.merge(emptyMap()).chapters shouldBe emptyList()
    }

    @Test
    fun `a preferred source becomes the trunk even with fewer chapters`() {
        val source1 = listOf(chapter(1L, 1.0), chapter(1L, 2.0), chapter(1L, 3.0), chapter(1L, 4.0), chapter(1L, 5.0))
        val source2 = listOf(chapter(2L, 1.0), chapter(2L, 2.0), chapter(2L, 3.0))

        val unified = NovelChapterAggregation.merge(
            chaptersByNovel = mapOf(1L to source1, 2L to source2),
            sourceIdByNovel = mapOf(1L to "src.a", 2L to "src.b"),
            preferredSourceIds = listOf("src.b"),
        ).chapters

        unified.numbers() shouldBe listOf(1.0, 2.0, 3.0, 4.0, 5.0)
        unified.first { it.chapterNumber == 1.0 }.novelId shouldBe 2L
        unified.first { it.chapterNumber == 4.0 }.novelId shouldBe 1L
    }

    @Test
    fun `member ranking overrides the preferred-source list`() {
        val source1 = listOf(chapter(1L, 1.0), chapter(1L, 2.0), chapter(1L, 3.0))
        val source2 = listOf(chapter(2L, 1.0), chapter(2L, 2.0))

        val unified = NovelChapterAggregation.merge(
            chaptersByNovel = mapOf(1L to source1, 2L to source2),
            sourceIdByNovel = mapOf(1L to "src.a", 2L to "src.b"),
            preferredSourceIds = listOf("src.a"), // would rank member 1 first
            memberRanking = listOf(2L, 1L), // but the per-group override wins
        ).chapters

        unified.first { it.chapterNumber == 1.0 }.novelId shouldBe 2L
    }

    @Test
    fun `two sources counting differently still come out in reading order`() {
        // The shape that broke: both sources number by their own site's position, so the same chapter
        // is 11 on one and 1 on the other. Only the titles agree, and the order must follow them.
        val trunk = listOf(
            chapter(1L, 11.0, "Alpha"),
            chapter(1L, 12.0, "Bravo"),
            chapter(1L, 13.0, "Charlie"),
        )
        val other = listOf(
            chapter(2L, 1.0, "Alpha"),
            chapter(2L, 2.0, "Bravo"),
            chapter(2L, 3.0, "Charlie"),
            chapter(2L, 4.0, "Delta"),
        )

        val unified = NovelChapterAggregation.merge(mapOf(1L to trunk, 2L to other)).chapters

        unified.map { it.name } shouldBe listOf("Alpha", "Bravo", "Charlie", "Delta")
        unified.map { it.sourceOrder } shouldBe listOf(0L, 1L, 2L, 3L)
    }

    @Test
    fun `a chapter only the other source has lands between its neighbours`() {
        val trunk = listOf(chapter(1L, 1.0, "Alpha"), chapter(1L, 3.0, "Charlie"))
        val other = listOf(chapter(2L, 1.0, "Alpha"), chapter(2L, 2.0, "Bravo"), chapter(2L, 3.0, "Charlie"))

        val unified = NovelChapterAggregation.merge(mapOf(1L to trunk, 2L to other)).chapters

        unified.map { it.name } shouldBe listOf("Alpha", "Bravo", "Charlie")
    }

    /** Two volumes that each close on an afterword, whose titles normalize to the same identity. */
    private fun volumes(novelId: Long) = listOf(
        chapter(novelId, 1.0, "Vol 1 Ch 1 Arrival"),
        chapter(novelId, 2.0, "Vol 1 Afterword"),
        chapter(novelId, 3.0, "Vol 2 Ch 1 Journey"),
        chapter(novelId, 4.0, "Vol 2 Afterword"),
        chapter(novelId, 5.0, "Vol 3 Ch 1 End"),
    )

    @Test
    fun `a title repeated per volume pairs each copy with its own volume`() {
        val trunk = volumes(1L)
        val other = volumes(2L)

        val unitOf = NovelChapterAggregation.merge(mapOf(1L to trunk, 2L to other)).units
            .associate { it.chapterId to it.unit }

        unitOf[other[3].id] shouldBe unitOf[trunk[3].id]
    }

    @Test
    fun `a chapter only the other source has after a repeated title lands in its own volume`() {
        val trunk = volumes(1L)
        val other = volumes(2L).toMutableList().apply { add(4, chapter(2L, 4.5, "Vol 2 Bonus Story")) }

        val unified = NovelChapterAggregation.merge(
            mapOf(1L to trunk, 2L to other),
            memberRanking = listOf(1L, 2L),
        ).chapters

        unified.map { it.name } shouldBe listOf(
            "Vol 1 Ch 1 Arrival",
            "Vol 1 Afterword",
            "Vol 2 Ch 1 Journey",
            "Vol 2 Afterword",
            "Vol 2 Bonus Story",
            "Vol 3 Ch 1 End",
        )
    }

    /** The merged chapter each of [chapters] landed in, trunk-first ranking. */
    private fun unitsOf(
        trunk: List<NovelChapter>,
        other: List<NovelChapter>,
        chapters: List<NovelChapter>,
    ): List<Int?> {
        val unitOf = NovelChapterAggregation.merge(mapOf(1L to trunk, 2L to other), memberRanking = listOf(1L, 2L))
            .units.associate { it.chapterId to it.unit }
        return chapters.map { unitOf[it.id] }
    }

    @Test
    fun `a titled run pairs with the trunk's run of number-only names between the same chapters`() {
        // One site names a chapter "685 Chapter 685", which carries no title text, the other titles it.
        val trunk = listOf(
            chapter(1L, 684.0, "Alpha"),
            chapter(1L, 685.0, "685 Chapter 685"),
            chapter(1L, 686.0, "686 Chapter 686"),
            chapter(1L, 687.0, "Bravo"),
        )
        val other = listOf(
            chapter(2L, 684.0, "Alpha"),
            chapter(2L, 685.0, "CH.685 Lessons at the Spire"),
            chapter(2L, 686.0, "CH.686 Departure"),
            chapter(2L, 687.0, "Bravo"),
        )

        unitsOf(trunk, other, other) shouldBe unitsOf(trunk, other, trunk)
    }

    @Test
    fun `a title repeated inside such a run does not pair with its earlier namesake`() {
        // The sibling already supplied the earlier "Infiltration", so its later one is a new chapter
        // of the run, never a second copy of chapter 2.
        val trunk = listOf(
            chapter(1L, 1.0, "Alpha"),
            chapter(1L, 2.0, "Infiltration"),
            chapter(1L, 3.0, "Bravo"),
            chapter(1L, 685.0, "685 Chapter 685"),
            chapter(1L, 686.0, "686 Chapter 686"),
            chapter(1L, 687.0, "687 Chapter 687"),
            chapter(1L, 688.0, "Omega"),
        )
        val other = listOf(
            chapter(2L, 1.0, "Alpha"),
            chapter(2L, 2.0, "Infiltration"),
            chapter(2L, 3.0, "Bravo"),
            chapter(2L, 685.0, "CH.685 Lessons at the Spire"),
            chapter(2L, 686.0, "CH.686 Infiltration"),
            chapter(2L, 687.0, "CH.687 Departure"),
            chapter(2L, 688.0, "Omega"),
        )

        unitsOf(trunk, other, other) shouldBe unitsOf(trunk, other, trunk)
    }

    @Test
    fun `a title still matches a chapter its source only paired by position`() {
        // The sibling numbers two ahead, so its "Chapter 1" pairs with "Echoes" by position first.
        val trunk = listOf(
            chapter(1L, 1.0, "Alpha"),
            chapter(1L, 2.0, "Echoes"),
            chapter(1L, 3.0, "Chapter 3"),
            chapter(1L, 4.0, "Bravo"),
        )
        val other = listOf(
            chapter(2L, 1.0, "Alpha"),
            chapter(2L, 9.0, "Chapter 1"),
            chapter(2L, 3.0, "Chapter 3"),
            chapter(2L, 4.0, "Echoes"),
            chapter(2L, 5.0, "Bravo"),
        )

        unitsOf(trunk, other, other.filter { it.name == "Echoes" }) shouldBe
            unitsOf(trunk, other, trunk.filter { it.name == "Echoes" })
    }

    @ParameterizedTest
    @ValueSource(strings = ["Court's", "Court\u2019s", "Court\u201Cs", "Court\uFFFDs", "Cou\u200Brts"])
    fun `a title matches across an apostrophe one source drops`(spelling: String) {
        // One site writes "Heavenly Courts Crisis", another the possessive, which once split into "court s".
        val trunk = listOf(chapter(1L, 1.0, "Alpha"), chapter(1L, 2.0, "Heavenly Courts Crisis"))
        val other = listOf(chapter(2L, 1.0, "Alpha"), chapter(2L, 2.0, "2: Heavenly $spelling Crisis"))

        unitsOf(trunk, other, other) shouldBe unitsOf(trunk, other, trunk)
    }

    @Test
    fun `a source repeating a title far apart pairs only its nearer copy with the trunk's`() {
        // The trunk misspells the earlier chapter, so the sibling's early "Into the Storm" has no
        // counterpart; matching it to the trunk's later one gave that chapter two of the sibling's.
        val trunk = listOf(
            chapter(1L, 1.0, "Alpha"),
            chapter(1L, 2.0, "lnto the Storm"),
            chapter(1L, 3.0, "Bravo"),
            chapter(1L, 4.0, "Charlie"),
            chapter(1L, 5.0, "Delta"),
            chapter(1L, 6.0, "Into the Storm"),
            chapter(1L, 7.0, "Echo"),
        )
        val other = trunk.map { chapter(2L, it.chapterNumber, it.name.replace("lnto", "Into")) }

        unitsOf(trunk, other, other).distinct().size shouldBe other.size
    }

    @Test
    fun `a number-only name pairs by the number it shows, not the one its source stored`() {
        // One site stores its own list position, two past the chapter its name shows.
        val names = listOf("Alpha", "Chapter 2", "Chapter 3", "Chapter 4: Bravo", "Chapter 5", "Charlie")
        val trunk = names.mapIndexed { index, name -> chapter(1L, index + 1.0, name) }
        val other = names.mapIndexed { index, name -> chapter(2L, index + 3.0, name) }

        unitsOf(trunk, other, other) shouldBe unitsOf(trunk, other, trunk)
    }

    @Test
    fun `two different titles between the same chapters never pair`() {
        val trunk = listOf(chapter(1L, 1.0, "Alpha"), chapter(1L, 2.0, "Interlude"), chapter(1L, 3.0, "Bravo"))
        val other = listOf(chapter(2L, 1.0, "Alpha"), chapter(2L, 2.0, "Side Story"), chapter(2L, 3.0, "Bravo"))

        val unified = NovelChapterAggregation.merge(mapOf(1L to trunk, 2L to other), memberRanking = listOf(1L, 2L))

        unified.chapters.map { it.name } shouldBe listOf("Alpha", "Side Story", "Interlude", "Bravo")
    }

    private fun chapters(novelId: Long, names: List<String>) =
        names.mapIndexed { index, name -> chapter(novelId, index + 1.0, name) }

    /** Which trunk chapter each of [other] was folded into, by name, for the ones that were. */
    private fun foldedInto(
        trunk: List<String>,
        other: List<String>,
        corrections: Map<String, Double> = emptyMap(),
        marks: Map<String, CopyMark> = emptyMap(),
        third: List<String> = emptyList(),
    ): Map<String, String> {
        val first = chapters(1L, trunk)
        val second = chapters(2L, other)
        val units = NovelChapterAggregation.merge(
            mapOf(1L to first, 2L to second, 3L to chapters(3L, third)),
            memberRanking = listOf(1L, 2L, 3L),
            corrections = second.mapNotNull { held -> corrections[held.name]?.let { held.id to it } }.toMap(),
            marks = (first + second).mapNotNull { held -> marks[held.name]?.let { held.id to it } }.toMap(),
        ).units.associate { it.chapterId to it.unit }
        val trunkOf = first.associate { units.getValue(it.id) to it.name }
        return second.mapNotNull { held -> trunkOf[units[held.id]]?.let { held.name to it } }.toMap()
    }

    @Test
    fun `a chapter kept separate stays out of a run and leaves the rest of it paired`() {
        val folded = foldedInto(titles(1..6), plain(1..6), marks = mapOf("Chapter 3" to CopyMark.KeepSeparate))

        folded shouldBe (plain(1..6).zip(titles(1..6)).toMap() - "Chapter 3")
    }

    /** The numbers differ, so only the titles around them and their places pair the untitled chapters. */
    @Test
    fun `separating a title cannot justify a shift between different numbers`() {
        val folded = foldedInto(
            listOf("Start", "Chapter 2", "Alpha", "Chapter 4", "End"),
            listOf("Start", "Chapter 12", "Alpha", "Chapter 14", "End"),
            marks = mapOf("Alpha" to CopyMark.KeepSeparate),
        )

        folded shouldBe
            mapOf("Start" to "Start", "End" to "End")
    }

    @Test
    fun `chapters marked the same share a row though their names differ`() {
        val same = CopyMark.Group(1L)
        val trunk = listOf("Alpha", "Bravo", "Charlie")

        foldedInto(trunk, listOf("Alpha", "Beta", "Charlie"), marks = mapOf("Bravo" to same, "Beta" to same)) shouldBe
            mapOf("Alpha" to "Alpha", "Beta" to "Bravo", "Charlie" to "Charlie")
    }

    /** With no title and no number nothing can place it, and it would leave the list if the mark did not. */
    @Test
    fun `a nameless chapter kept separate keeps a row`() {
        val trunk = chapters(1L, listOf("Alpha", "Bravo"))
        val other = listOf(chapter(2L, 1.0, "Alpha"), chapter(2L, -1.0, "Chapter"))

        val merged = NovelChapterAggregation.merge(
            mapOf(1L to trunk, 2L to other),
            memberRanking = listOf(1L, 2L),
            marks = mapOf(other[1].id to CopyMark.KeepSeparate),
        )

        merged.chapters.map { it.name }.toSet() shouldBe setOf("Alpha", "Bravo", "Chapter")
    }

    /** The chapters before a joined one pair only where their numbers line up, which a prologue's cannot. */
    @Test
    fun `joining two chapters leaves the one before them to its number`() {
        val trunk = listOf("Prologue", "Side Story: Dawn", "Chapter 1: Alpha")
        val same = CopyMark.Group(1L)

        val folded = foldedInto(
            trunk,
            listOf("Chapter 1", "Side story"),
            marks = mapOf("Side Story: Dawn" to same, "Side story" to same),
        )

        folded shouldBe mapOf("Chapter 1" to "Chapter 1: Alpha", "Side story" to "Side Story: Dawn")
    }

    /** Joining a sibling's 5 to its 5.5 says nothing about which row its 5 belongs on. */
    @Test
    fun `joining two chapters of one source leaves each where its name puts it`() {
        val trunk = titles(2..6)
        val same = CopyMark.Group(1L)

        foldedInto(
            trunk,
            listOf("Chapter 4", "Chapter 5", "Chapter 5.5", "Chapter 6"),
            marks = mapOf("Chapter 5" to same, "Chapter 5.5" to same),
        ) shouldBe mapOf(
            "Chapter 4" to trunk[2],
            "Chapter 5" to trunk[3],
            "Chapter 5.5" to trunk[3],
            "Chapter 6" to trunk[4],
        )
    }

    /** Each shows the number of a different row, and the first one's is where both go. */
    @Test
    fun `two untitled chapters marked the same share the row of the first`() {
        val same = CopyMark.Group(1L)
        val trunk = listOf("Start", "Chapter 5: Alpha", "Chapter 6: Bravo", "Chapter 7: Charlie")

        foldedInto(
            trunk,
            listOf("Start", "Chapter 5", "Chapter 6"),
            marks = mapOf(
                "Chapter 5" to same,
                "Chapter 6" to same,
            ),
        )
            .minus("Start") shouldBe mapOf("Chapter 5" to "Chapter 5: Alpha", "Chapter 6" to "Chapter 5: Alpha")
    }

    /** Neither has a row yet when its run is compared, so the first one placed has to be found again. */
    @Test
    fun `two chapters of one run marked the same share the first one's row`() {
        val same = CopyMark.Group(1L)
        val first = chapters(1L, listOf("Alpha", "Delta"))
        val second = chapters(2L, listOf("Alpha", "Beta", "Gamma", "Delta"))

        val merged = NovelChapterAggregation.merge(
            mapOf(1L to first, 2L to second),
            memberRanking = listOf(1L, 2L),
            marks = mapOf(second[1].id to same, second[2].id to same),
        )

        merged.chapters.map { it.name } shouldBe listOf("Alpha", "Beta", "Delta")
    }

    private fun titles(numbers: Iterable<Int>) = numbers.map { "Chapter $it: Story ${'a' + it % 26}${'a' + it / 26}" }

    private fun plain(numbers: Iterable<Int>) = numbers.map { "Chapter $it" }

    @Test
    fun `a source naming chapters by number only folds into one that titles them, past a chapter either lacks`() {
        // The titled source lacks 5 and runs on past the other, whose last chapter is marked as pictures.
        val trunk = plain(1..2) + titles(listOf(3, 4, 6, 7)) + plain(8..9) + titles(10..15)
        val other = plain(1..11) + "Chapter 12 [IMG]"

        val merged = NovelChapterAggregation.merge(
            mapOf(1L to chapters(1L, trunk), 2L to chapters(2L, other)),
            memberRanking = listOf(1L, 2L),
        )

        merged.chapters.map { it.name } shouldBe trunk.take(4) + "Chapter 5" + trunk.drop(4)
    }

    @Test
    fun `a titled source folds into a trunk naming chapters by number only`() {
        val titled = titles(listOf(1, 2, 4, 5))

        foldedInto(plain(1..6), titled) shouldBe titled.zip(plain(listOf(1, 2, 4, 5))).toMap()
    }

    @Test
    fun `a run nothing closes still folds when the next match lies behind it`() {
        val trunk = listOf("Notice", "Chapter 1") + titles(2..6)

        foldedInto(trunk, plain(1..4) + "Notice").keys shouldBe (plain(1..4) + "Notice").toSet()
    }

    @Test
    fun `numbers do not fold chapters once a shared title shows the sources counting apart`() {
        val trunk = listOf("Chapter 1: Alpha", "Chapter 2: Bravo", "Chapter 3: Charlie", "Chapter 4: Delta")
        val other = listOf("Chapter 1", "Chapter 2: Alpha", "Chapter 3", "Chapter 4")

        foldedInto(trunk, other) shouldBe mapOf("Chapter 2: Alpha" to "Chapter 1: Alpha")
    }

    @Test
    fun `numbers do not fold chapters of a source counting each volume from the start`() {
        // Its second volume runs longer, so 4 and 5 are each shown once and are really chapters 7 and 8.
        val volumes = titles(1..3) + listOf("One", "Two", "Three", "Four", "Five")
            .mapIndexed { index, title -> "Chapter ${index + 1}: Volume Two $title" }

        foldedInto(volumes, plain(1..7)) shouldBe emptyMap()
        foldedInto(plain(1..9), volumes) shouldBe emptyMap()
    }

    @Test
    fun `numbers do not fold a second volume that starts after a shared chapter`() {
        val trunk = plain(1..3) + listOf("Chapter 1: Foo", "Chapter 2: Bar", "Chapter 3: Baz", "Chapter 4: Qux")

        foldedInto(trunk, plain(1..5)).keys shouldBe plain(1..3).toSet()
    }

    @Test
    fun `chapters titled differently under one number stay apart`() {
        val trunk = plain(1..1) + listOf("Chapter 2: Hero Miia", "Chapter 3: Contact", "Chapter 4: Pursuit")
        val other = plain(1..1) + listOf("Chapter 2: Meer the Brave", "Chapter 3")

        foldedInto(trunk, other) shouldBe mapOf("Chapter 1" to "Chapter 1", "Chapter 3" to "Chapter 3: Contact")
    }

    @Test
    fun `one source's two chapters of a number never both fold into one`() {
        // The second 2 is a different story, posted after the source has already supplied its 2.
        val other = listOf("Chapter 1", "Chapter 2: Foo", "Chapter 3", "Chapter 2: Bar", "Chapter 4")

        foldedInto(plain(1..4), other).keys shouldBe other.toSet() - "Chapter 2: Bar"
    }

    @Test
    fun `equal runs each missing a different chapter fold by number, not by position`() {
        val trunk = plain(1..1) + titles(listOf(2, 4, 5)) + plain(6..6)
        val other = plain(listOf(1, 2, 3, 4, 6))

        foldedInto(trunk, other) shouldBe
            plain(listOf(1, 2, 4, 6)).zip(listOf(trunk[0], trunk[1], trunk[2], trunk[4])).toMap()
    }

    @Test
    fun `a chapter from a source counting apart lends no number to a third source`() {
        val trunk = chapters(1L, listOf("Chapter 1: Alpha", "Chapter 2: Bravo"))
        val apart = chapters(2L, listOf("Chapter 3: Alpha", "Chapter 4: Bravo", "Chapter 5: Charlie"))
        val third = chapters(3L, listOf("Chapter 1: Alpha", "Chapter 2: Bravo", "Chapter 3", "Chapter 4", "Chapter 5"))

        val merged = NovelChapterAggregation.merge(
            mapOf(1L to trunk, 2L to apart, 3L to third),
            memberRanking = listOf(1L, 2L, 3L),
        )

        merged.chapters.map { it.name }.toSet() shouldBe
            (trunk.map { it.name } + "Chapter 5: Charlie" + plain(3..5)).toSet()
    }

    @Test
    fun `two chapters listed the other way round still fold`() {
        val swapped = titles(listOf(1, 3, 2, 4))

        foldedInto(swapped, plain(1..4)).size shouldBe 4
    }

    @ParameterizedTest
    @ValueSource(strings = ["Side Story: Treant", "Chapter 3.5: Interlude", "Chapter 3: Again"])
    fun `a number that is only a place in the list folds nothing past an extra chapter`(extra: String) {
        // "Chapter 4" may be the extra one, since this source names every chapter by its place.
        val titled = titles(1..3) + extra + titles(4..7)

        foldedInto(titled, plain(1..6)).keys.intersect(plain(1..2) + plain(4..6)) shouldBe plain(1..2).toSet()
        foldedInto(plain(1..6), titled).values.intersect(plain(1..2) + plain(4..6)) shouldBe plain(1..2).toSet()
    }

    @Test
    fun `numbers fold past an extra chapter once a shared title shows the sources agreeing`() {
        val trunk = listOf("Prologue") + titles(1..6)
        val other = plain(1..3) + titles(4..4) + plain(5..6)

        foldedInto(trunk, other).keys shouldBe other.toSet()
    }

    @Test
    fun `numbers with a gap are the chapters' own and fold past an extra chapter`() {
        val trunk = listOf("Prologue") + titles(1..6)
        val other = plain(listOf(1, 2, 4, 5, 6))

        foldedInto(trunk, other).keys shouldBe other.toSet()
    }

    /** The merged list's rows, each as the names folded into it. */
    private fun rowsOf(vararg sources: List<String>): Set<Set<String>> {
        val bySource = sources.withIndex().associate { (index, names) -> index + 1L to chapters(index + 1L, names) }
        val names = bySource.values.flatten().associate { it.id to it.name }
        return NovelChapterAggregation.merge(bySource, memberRanking = bySource.keys.toList()).units
            .groupBy({ it.unit }, { names.getValue(it.chapterId) }).values.mapTo(HashSet()) { it.toSet() }
    }

    @Test
    fun `a third source finds a title already folded into a chapter that shows none`() {
        val titled = listOf("Chapter 1: Alpha", "Chapter 2: Bravo", "Chapter 3: Charlie", "Chapter 4: Delta")
        val shifted = listOf("Chapter 2: Alpha", "Chapter 3: Bravo", "Chapter 4: Charlie", "Chapter 5: Delta")

        rowsOf(plain(1..5), titled, shifted) shouldBe
            plain(1..5).mapIndexed { i, name -> setOfNotNull(name, titled.getOrNull(i), shifted.getOrNull(i)) }.toSet()
    }

    @Test
    fun `two sources' different titles never fold into one chapter that shows none`() {
        rowsOf(plain(1..1), listOf("Chapter 1: Alpha"), listOf("Chapter 1: Bravo")) shouldBe
            setOf(setOf("Chapter 1", "Chapter 1: Alpha"), setOf("Chapter 1: Bravo"))
    }

    /** A shared chapter after the run folds it by position, which once let a second title into the same chapter. */
    @Test
    fun `different titles never fold into one chapter that shows none though a shared chapter closes the run`() {
        val around = { middle: String -> listOf("Chapter 1: Start", middle, "Chapter 3: End") }

        rowsOf(around("Chapter 2"), around("Chapter 2: Alpha"), around("Chapter 2: Bravo")) shouldBe setOf(
            setOf("Chapter 1: Start"),
            setOf("Chapter 2", "Chapter 2: Alpha"),
            setOf("Chapter 2: Bravo"),
            setOf("Chapter 3: End"),
        )
    }

    /** The first one named the row it folded into, which the second then matched by title over its own number. */
    @Test
    fun `a source repeating a title never folds both of its chapters into one`() {
        rowsOf(
            listOf("Chapter 1: Start", "Chapter 2", "Chapter 3: End", "Chapter 4"),
            listOf("Chapter 1: Start", "Chapter 2: Reunion", "Chapter 3: End", "Chapter 4: Reunion"),
        ) shouldBe setOf(
            setOf("Chapter 1: Start"),
            setOf("Chapter 2", "Chapter 2: Reunion"),
            setOf("Chapter 3: End"),
            setOf("Chapter 4", "Chapter 4: Reunion"),
        )
    }

    @Test
    fun `chapters of different volumes do not fold by number`() {
        val trunk = titles(1..4).map { "Volume 1 $it" }

        foldedInto(trunk, plain(listOf(1, 3, 4)).map { "Volume 2 $it" }) shouldBe emptyMap()
        foldedInto(trunk, plain(listOf(1, 3, 4)).map { "Volume 1 $it" }).size shouldBe 3
    }

    @Test
    fun `a chapter showing no number does not hide that the next volume counts again`() {
        val second = listOf("Four", "Five", "Six", "Seven", "Eight").mapIndexed { i, title ->
            "Chapter ${i + 1}: $title"
        }
        val shared = plain(1..3) + "Interlude"

        foldedInto(titles(1..3) + "Interlude" + second, shared + plain(4..5)).keys shouldBe shared.toSet()
        foldedInto(shared + plain(4..5), titles(1..3) + "Interlude" + second).keys shouldBe
            (titles(1..3) + "Interlude").toSet()
    }

    @Test
    fun `a run agreeing by position and number folds though a source skips the next number`() {
        val trunk = listOf("Chapter 1: Alpha", "Chapter 2: Bravo", "Chapter 3: Charlie", "Chapter 4: Delta")
        val other = listOf("Chapter 1: Alpha", "Chapter 2", "Chapter 3", "Chapter 5: Delta")

        foldedInto(trunk, other) shouldBe other.zip(trunk).toMap()
    }

    @Test
    fun `a shared title numbered as a part does not mean the sources count apart`() {
        val trunk = listOf("Chapter 1: Alpha", "Chapter 2: Bravo", "Chapter 3: Charlie")
        val other = listOf("Chapter 1.1: Alpha", "Chapter 2", "Chapter 3: Charlie")

        foldedInto(trunk, other) shouldBe other.zip(trunk).toMap()
    }

    /** The merged list's rows in order, each by the name it shows. */
    private fun listed(vararg sources: List<String>): List<String> =
        NovelChapterAggregation.merge(
            sources.withIndex().associate { (index, names) -> index + 1L to chapters(index + 1L, names) },
            memberRanking = sources.indices.map { it + 1L },
        ).chapters.map { it.name }

    private val sixTitled = listOf("Alpha", "Bravo", "Charlie", "Delta", "Echo", "Foxtrot")
        .mapIndexed { index, title -> "Chapter ${index + 1}: $title" }

    @Test
    fun `chapters fold by number past a shared title numbered as a part`() {
        val other = listOf("Chapter 10", "Chapter 10.5: Bravo", "Chapter 12", "Chapter 14")
        val trunk = listOf("Chapter 10: Alpha", "Chapter 11: Bravo", "Chapter 12: Charlie", "Chapter 13: Delta")

        foldedInto(trunk, other) shouldBe other.take(3).zip(trunk).toMap()
    }

    @Test
    fun `a run between titles counted apart does not fold though its own number agrees`() {
        val other = listOf("Chapter 5: Alpha", "Chapter 6", "Chapter 11: Bravo")

        foldedInto(listOf("Chapter 3: Alpha", "Chapter 6: Golf", "Chapter 9: Bravo"), other).keys shouldBe
            setOf("Chapter 5: Alpha", "Chapter 11: Bravo")
        foldedInto(listOf("Chapter 3: Alpha", "Chapter 6", "Chapter 9: Bravo"), other).keys shouldBe
            setOf("Chapter 5: Alpha", "Chapter 11: Bravo")
    }

    @Test
    fun `a bare number from a source counting apart is not found by a third source`() {
        listed(sixTitled.take(2), listOf("Chapter 11: Alpha", "Chapter 3"), listOf("Chapter 1: Alpha", "Chapter 3"))
            .size shouldBe 4
    }

    @Test
    fun `a run before the title showing the sources agree again stays apart`() {
        foldedInto(sixTitled, listOf("Chapter 3: Alpha", "Chapter 4", "Chapter 6: Foxtrot")).keys shouldBe
            setOf("Chapter 3: Alpha", "Chapter 6: Foxtrot")
    }

    @Test
    fun `a chapter one source lists twice folds once`() {
        listed(sixTitled, listOf("Chapter 2: Bravo", "Chapter 4", "Chapter 1: Alpha", "Chapter 4")).size shouldBe 7
    }

    /** One of them may be a part or a notice, and nothing says which is the chapter. */
    @Test
    fun `a number shown several times running folds none of them and leaves the rest folding`() {
        val other = listOf("Chapter 2: Bravo", "Chapter 3", "Chapter 3", "Chapter 3", "Chapter 4")

        foldedInto(sixTitled.drop(1), other).keys shouldBe setOf("Chapter 2: Bravo", "Chapter 4")
    }

    @Test
    fun `one earlier chapter posted again does not read as a new volume`() {
        foldedInto(sixTitled.drop(1), listOf("Chapter 2: Bravo", "Chapter 4", "Chapter 2", "Chapter 5")).keys shouldBe
            setOf("Chapter 2: Bravo", "Chapter 4", "Chapter 5")
    }

    @Test
    fun `numbers starting over after a shared chapter the other source leaves unnumbered stay apart`() {
        foldedInto(
            listOf("Homecoming", "Chapter 1: Alpha", "Chapter 2: Bravo"),
            listOf("Chapter 10: Homecoming") + plain(1..3),
        ).keys shouldBe setOf("Chapter 10: Homecoming")
    }

    @Test
    fun `chapters only one source has keep their place when it lists the shared ones backwards`() {
        listed(sixTitled.drop(1), listOf("Chapter 2: Bravo", "Chapter 5", "Omen", "Chapter 3", "Wager")) shouldBe
            sixTitled.subList(1, 3) + "Wager" + sixTitled.subList(3, 5) + "Omen" + sixTitled.last()
    }

    @Test
    fun `a source matched by number only still continues the list`() {
        val trunk = sixTitled.take(3)

        listed(trunk, listOf("Chapter 2", "Chapter 3", "Chapter 9")) shouldBe trunk + "Chapter 9"
    }

    // Each closes on a shared chapter that is itself the extra, or that shows no number on one side.
    @Test
    fun `a number that is only a place in the list folds nothing past a shared extra chapter`() {
        val part = listOf("Chapter 1", "Chapter 2", "Chapter 2.5: Charlie", "Chapter 3", "Chapter 4")
        foldedInto(sixTitled.take(5), part).keys shouldBe part.take(3).toSet()

        val counted = listOf("Chapter 1", "Chapter 2: Duel", "Chapter 3", "Chapter 4")
        foldedInto(listOf("Chapter 1: Alpha", "Duel", "Chapter 2: Bravo", "Chapter 3: Charlie"), counted).keys shouldBe
            counted.take(2).toSet()
    }

    @Test
    fun `a third source's place in the list folds nothing past an extra chapter an earlier source had`() {
        val trunk = listOf("Chapter 1: Alpha", "Side Story", "Chapter 2: Bravo", "Chapter 4: Delta", "Chapter 5: Echo")
        val apart = listOf("Chapter 11: Alpha", "Chapter 12: Bravo", "Chapter 13: Golf", "Chapter 14: Delta")
        val places = listOf("Chapter 1: Alpha", "Chapter 2", "Chapter 3", "Chapter 4: Golf", "Chapter 5", "Chapter 6")

        listed(trunk, apart, places).size shouldBe 10
    }

    @Test
    fun `a third source's own extra chapter keeps it off numbers that are only places`() {
        val places =
            listOf("Chapter 1: Alpha", "Chapter 2: Bravo", "Chapter 3: Charlie", "Chapter 4: Delta", "Chapter 5: Echo")

        listed(listOf("Alpha", "Bravo", "Charlie"), places, listOf("Interlude", "Chapter 2: Charlie", "Chapter 5"))
            .size shouldBe 7
    }

    /** The number restarts in each volume, so the number alone names a chapter of the wrong one. */
    @Test
    fun `a number names a chapter only within the volume the name shows`() {
        val trunk = listOf("Volume 1 Chapter 1", "Volume 1 Chapter 2", "Volume 2 Chapter 1", "Volume 2 Chapter 2")
        val other = listOf("Volume 2 Chapter 1", "Volume 2 Chapter 2", "Volume 2 Chapter 3")

        listed(trunk, other) shouldBe trunk + "Volume 2 Chapter 3"
        foldedInto(trunk, other).all { (held, shown) -> held == shown } shouldBe true
    }

    @Test
    fun `a number that starts over in each volume does not name one counted straight through`() {
        val perVolume = (1..3).map { "Vol. 1 Chapter $it" } + (1..4).map { "Vol. 2 Chapter $it" }
        val straight = plain(1..9)

        foldedInto(straight, perVolume).none { (held, shown) ->
            held.startsWith("Vol. 2") && held.endsWith(shown)
        } shouldBe
            true
        foldedInto(perVolume, straight).none { (held, shown) ->
            shown.startsWith("Vol. 2") && shown.endsWith(held)
        } shouldBe
            true
    }

    /** Each list shows by itself that its later volume or season starts over, by its first chapter if nothing else. */
    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = ["1-4|S2:1-3", "1-4|Vol. 2:1-1", "|Vol. 2:1-3", "1-4|Vol. 2:3-4"])
    fun `a later volume that starts over is never folded into chapters showing no volume`(list: String) {
        fun range(text: String) = text.split('-').let { (from, to) -> from.toInt()..to.toInt() }
        val (first, later) = list.split('|')
        val (volume, numbers) = later.split(':')
        val inVolume = range(numbers).map { "$volume Chapter $it" }
        val source = (if (first.isEmpty()) emptyList() else plain(range(first))) + inVolume

        foldedInto(plain(1..5), source).keys.intersect(inVolume.toSet()) shouldBe emptySet()
        foldedInto(titles(1..5), source).keys.intersect(inVolume.toSet()) shouldBe emptySet()
    }

    @ParameterizedTest
    @ValueSource(strings = ["", "Chapter %d: "])
    fun `a shared title is one chapter though its number repeats in another volume`(prefix: String) {
        val titles = listOf("Alpha", "Beta", "Gamma", "Delta", "Epsilon")
        val volumes = listOf("1 Chapter 1", "1 Chapter 2", "2 Chapter 1", "2 Chapter 2", "2 Chapter 3")
        val sources = mapOf(
            1L to
                titles.mapIndexed { i, it ->
                    chapter(1, listOf(1.0, 2.0, 1.0, 2.0, 3.0)[i], "Vol. ${volumes[i]}: $it")
                },
            2L to titles.mapIndexed { i, it -> chapter(2, i + 1.0, prefix.format(i + 1) + it) },
        )
        for (ranking in listOf(listOf(1L, 2L), listOf(2L, 1L))) {
            NovelChapterAggregation.merge(sources, memberRanking = ranking).chapters.size shouldBe 5
        }
    }

    /** Both parts are stored by list position, where "(2)" sits at the next chapter's number. */
    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = ["Chapter 3 (2)", "Chapter 3 Part 2", "Book 2 Chapter 4", "Volume 4"])
    fun `a name stating no single chapter number is never folded into a numbered chapter`(name: String) {
        val held = chapter(2L, 4.0, name)
        val trunk = chapters(1L, plain(1..5))

        val merged = NovelChapterAggregation.merge(
            mapOf(1L to trunk, 2L to listOf(held)),
            memberRanking = listOf(1L, 2L),
        )

        merged.chapters.map { it.name } shouldBe trunk.map { it.name } + name
    }

    @Test
    fun `parts of one chapter are told apart, and matched to the same part`() {
        foldedInto(
            listOf("Chapter 1", "Chapter 45 (1)"),
            listOf("Chapter 1", "Chapter 45 Part 1", "Chapter 45 (2)"),
        ) shouldBe
            mapOf("Chapter 1" to "Chapter 1", "Chapter 45 Part 1" to "Chapter 45 (1)")
    }

    @Test
    fun `titles a mark tells apart in another script are different`() {
        listed(listOf("第1話 かき"), listOf("第2話 がき")).size shouldBe 2
    }

    /** A shared title closes the run before the list starts over, so the run alone does not show it. */
    @Test
    fun `a number that starts over in each volume does not name a titled chapter counted straight through`() {
        val shared = titles(listOf(7)).single()
        val perVolume = listOf("Vol. 2 Chapter 4", "Vol. 2 Chapter 5", shared) + (1..5).map { "Vol. 3 Chapter $it" }

        foldedInto(titles(1..9), perVolume) shouldBe mapOf(shared to shared)
    }

    @Test
    fun `a bare chapter number cannot choose between two known volumes`() {
        val perVolume = listOf(1, 3, 4).map { "Vol. 1 Chapter $it" } + (1..4).map { "Vol. 2 Chapter $it" }

        foldedInto(plain(1..9), perVolume).filterKeys { it.startsWith("Vol. 1") } shouldBe emptyMap()
    }

    @Test
    fun `a number counted on across the volumes names the same chapter as one showing no volume`() {
        val counted = (1..3).map { "Vol. 1 Chapter $it" } + (4..6).map { "Vol. 2 Chapter $it" }

        foldedInto(plain(1..6), counted) shouldBe counted.zip(plain(1..6)).toMap()
    }

    @Test
    fun `a chapter of an earlier volume listed late is matched to that volume`() {
        val trunk = listOf("Volume 1 Chapter 1", "Volume 1 Chapter 2", "Volume 2 Chapter 1", "Volume 2 Chapter 2")
        val late = listOf("Volume 2 Chapter 2", "Volume 1 Chapter 1")

        foldedInto(trunk, late) shouldBe late.associateWith { it }
    }

    /** The stored number is a list position on some sites, so it must not stand in for the one shown. */
    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = ["Глава 12", "Capítulo 12", "第12章", "S2 Chapter 12", "v2 Chapter 12", "Vol2 Chapter 12"])
    fun `a name of label words and a chapter number is keyed on that number`(name: String) {
        NovelChapterAggregation.matchKey(chapter(1L, 40.0, name)) shouldBe "n:12.0"
    }

    @Test
    fun `a season or a short volume tag is read as the volume`() {
        val trunk = listOf("Season 1 Chapter 1", "Season 1 Chapter 2")

        listed(trunk, listOf("S2 Chapter 1", "S2 Chapter 2")).size shouldBe 4
        listed(listOf("v1 Chapter 1"), listOf("Vol2 Chapter 1")).size shouldBe 2
    }

    @Test
    fun `a title in another script names its chapter`() {
        val trunk = listOf("第1章 归来", "第2章 风起", "第3章 云涌")

        foldedInto(trunk, listOf("第11章 归来", "第12章 风起")) shouldBe
            mapOf("第11章 归来" to trunk[0], "第12章 风起" to trunk[1])
    }

    @Test
    fun `an extra named in another script is neither dropped nor folded into a chapter`() {
        listed(listOf("第1章", "第2章"), listOf("第1章", "番外1", "第2章", "后记")) shouldBe listOf("第1章", "番外1", "第2章", "后记")
        listed(listOf("Глава 1", "Глава 2"), listOf("Пролог", "Глава 1", "Глава 2")) shouldBe
            listOf("Пролог", "Глава 1", "Глава 2")
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = ["第12章", "12화", "第12話", "Глава 12", "Гл. 12", "Capítulo 12", "Chapitre 12", "Kapitel 12"])
    fun `a chapter labelled in another language is matched by its number`(name: String) {
        foldedInto(listOf("Chapter 11", "Chapter 12"), listOf(name)) shouldBe mapOf(name to "Chapter 12")
    }

    /** "cap" is a label word in Spanish and a word in English. */
    @Test
    fun `a label word inside a title stays part of it`() {
        listed(listOf("Chapter 1: Red Cap"), listOf("Chapter 7: Red")).size shouldBe 2
    }

    // It counts the prologue as chapter 1, which its names cannot show, so nothing past it folds unasked.
    @Test
    fun `one correction in a source numbering by place moves every chapter after it`() {
        val trunk = listOf("Prologue") + titles(1..5)

        foldedInto(trunk, plain(1..6)).keys shouldBe emptySet()
        foldedInto(trunk, plain(1..6), mapOf("Chapter 2" to 1.0)) shouldBe plain(2..6).zip(titles(1..5)).toMap()
    }

    @Test
    fun `a corrected chapter that shows its volume folds into a list that shows none`() {
        val volumes = plain(1..3).map { "Vol. 1 $it" } + plain(1..3).map { "Vol. 2 $it" }

        foldedInto(plain(1..6), volumes, mapOf("Vol. 2 Chapter 1" to 4.0))["Vol. 2 Chapter 1"] shouldBe "Chapter 4"
    }

    /** The other source counts a prologue, so its 4 is the leading source's 3 and not the chapter corrected to 4. */
    @Test
    fun `a corrected chapter of the leading source is not another count's chapter of that number`() {
        val leading =
            chapters(1L, listOf("Chapter 1: Dawn", "Chapter 2: Rain", "Chapter 3", "Chapter 5", "Chapter 5: End"))
        val other = chapters(
            2L,
            listOf("Chapter 1", "Chapter 2: Dawn", "Chapter 3: Rain", "Chapter 4", "Chapter 5", "Chapter 6: End"),
        )

        val merged = NovelChapterAggregation.merge(
            mapOf(1L to leading, 2L to other),
            memberRanking = listOf(1L, 2L),
            corrections = mapOf(leading[3].id to 4.0),
        )

        val unitOf = merged.units.associate { it.chapterId to it.unit }
        // The three named anchors survive. Neither the corrected 4 nor the unnamed 3
        // can be attached to another number by position alone.
        val anchors = listOf(0, 1, 4)
        anchors.map { unitOf[leading[it].id] } shouldBe anchors.map { unitOf[other[it + 1].id] }
        val otherUnits = other.map { unitOf.getValue(it.id) }
        leading.slice(2..3).none { unitOf[it.id] in otherUnits } shouldBe true
    }

    /** The third source has one chapter more, which a row the joined chapter took for itself would pair with. */
    @Test
    fun `joining a chapter to one elsewhere leaves its run no longer`() {
        val sources = listOf(
            listOf("Chapter 1: Alpha", "Chapter 2", "Chapter 3", "Chapter 4: Omega"),
            listOf("Chapter 2: Alpha", "Chapter 3", "Chapter 4", "Chapter 5: Omega"),
            listOf("Alpha", "Beta", "Gamma", "Side tale", "Omega"),
        ).withIndex().associate { (index, names) -> index + 1L to chapters(index + 1L, names) }
        val joined = sources.getValue(2L)[1]

        val merged = NovelChapterAggregation.merge(
            sources,
            memberRanking = listOf(1L, 2L, 3L),
            marks = mapOf(joined.id to CopyMark.Group(1L)),
        )

        merged.chapters.map { it.name } shouldContainAll listOf("Beta", "Gamma", "Side tale")
    }

    /** An extra keeps the runs from pairing by place, which leaves only the numbers, and they count apart. */
    @Test
    fun `a corrected chapter is not another count's chapter of that number beside an extra`() {
        val leading =
            chapters(1L, listOf("Chapter 1: Dawn", "Chapter 2: Rain", "Chapter 3", "Chapter 5", "Chapter 5: End"))
        val other = chapters(
            2L,
            listOf(
                "Chapter 1",
                "Chapter 2: Dawn",
                "Chapter 3: Rain",
                "Chapter 4",
                "Side story",
                "Chapter 5",
                "Chapter 6: End",
            ),
        )

        val units = NovelChapterAggregation.merge(
            mapOf(1L to leading, 2L to other),
            memberRanking = listOf(1L, 2L),
            corrections = mapOf(leading[3].id to 4.0),
        ).units

        val row = units.single { it.chapterId == leading[3].id }.unit
        units.filter { it.unit == row }.map { it.chapterId } shouldBe listOf(leading[3].id)
    }

    /** Nothing but their places pairs these chapters, so a joined one must not take up a second place. */
    @Test
    fun `joining rows by hand does not pair unrelated neighbors by position`() {
        val sources = listOf(
            listOf("Chapter 1: Dawn", "Chapter 2", "Chapter 3", "Chapter 4: Dusk", "Chapter 5"),
            listOf("Dawn", "Papa", "Quebec", "Dusk"),
            listOf("Dawn", "Romeo", "Sierra", "Dusk"),
        ).withIndex().associate { (index, names) -> index + 1L to chapters(index + 1L, names) }
        val joined = setOf("Chapter 2", "Papa", "Romeo", "Chapter 5")
        val names = sources.values.flatten().associate { it.id to it.name }

        val rows = NovelChapterAggregation.merge(
            sources,
            memberRanking = listOf(1L, 2L, 3L),
            marks = names.filterValues { it in joined }.mapValues { CopyMark.Group(1L) },
        ).units.groupBy({ it.unit }, { names.getValue(it.chapterId) }).values.map { it.toSet() }

        rows.toSet() shouldBe
            setOf(
                setOf("Chapter 1: Dawn", "Dawn"),
                joined,
                setOf("Chapter 3"),
                setOf("Quebec"),
                setOf("Sierra"),
                setOf("Chapter 4: Dusk", "Dusk"),
            )
    }

    @Test
    fun `a second correction in a source numbering by place takes over from the first`() {
        val trunk = listOf("Prologue") + plain(1..2) + "Interlude" + plain(3..5)

        val corrections = mapOf("Chapter 2" to 1.0, "Chapter 4" to 2.5, "Chapter 5" to 3.0)

        // Corrected numbers still align the two runs. Their positions cannot identify unnumbered extras.
        foldedInto(trunk, plain(1..7), corrections) shouldBe mapOf(
            "Chapter 2" to "Chapter 1",
            "Chapter 3" to "Chapter 2",
            "Chapter 5" to "Chapter 3",
            "Chapter 6" to "Chapter 4",
            "Chapter 7" to "Chapter 5",
        )
    }

    @Test
    fun `a correction in a source showing real numbers moves only its own chapter`() {
        foldedInto(plain(1..6), listOf("Chapter 1", "Chapter 4", "Chapter 5"), mapOf("Chapter 4" to 3.0)) shouldBe
            mapOf("Chapter 1" to "Chapter 1", "Chapter 4" to "Chapter 3", "Chapter 5" to "Chapter 5")
    }

    @Test
    fun `a corrected chapter folds though its source counts apart`() {
        foldedInto(sixTitled, listOf("Chapter 11: Alpha", "Chapter 3"), mapOf("Chapter 3" to 2.0)) shouldBe
            mapOf("Chapter 11: Alpha" to sixTitled[0], "Chapter 3" to sixTitled[1])
    }

    private val storyAbc = listOf("Chapter 1: Arrival", "Chapter 2: Quiet Harbour", "Chapter 3: Exile")

    @ParameterizedTest
    @ValueSource(strings = ["Quite Harbour", "QuietHarbour", "Quiet Harbou", "Quiet Harbour (Edited!)"])
    fun `a title spelled differently at one number shares the row, which shows the leading source's copy`(
        title: String,
    ) {
        val other = listOf(storyAbc[0], "Chapter 2: $title", storyAbc[2])

        listed(storyAbc, other) shouldBe storyAbc
        foldedInto(storyAbc, other) shouldBe other.zip(storyAbc).toMap()
    }

    @Test
    fun `a chapter read under another spelling is read for the group`() {
        val trunk = chapters(1L, storyAbc)
        val other = chapters(2L, listOf(storyAbc[0], "Chapter 2: Quite Harbour", storyAbc[2]))
            .map { it.copy(read = it.chapterNumber == 2.0) }

        readInOtherSources(mapOf(1L to trunk, 2L to other)) shouldBe setOf(trunk[1].id)
    }

    @ParameterizedTest
    @ValueSource(strings = ["Chapter 2: Quiet Harbour", "Chapter 2: Quite Harbour", "Chapter 2: Quite Harbou"])
    fun `a third source joins a row two spellings already share`(third: String) {
        val sources = arrayOf(storyAbc, listOf(storyAbc[0], "Chapter 2: Quite Harbour", storyAbc[2]))

        listed(*sources, listOf(storyAbc[0], third, storyAbc[2])) shouldBe storyAbc
    }

    /** The last source counts apart, so only the spelling itself finds the row, not the number. */
    @Test
    fun `a row is found by every spelling folded into it`() {
        val spelled = listOf("Quite Harbour", "Quiet Harbou")
            .map { listOf(storyAbc[0], "Chapter 2: $it", storyAbc[2]) }

        spelled.forEach { (_, title) ->
            val apart = listOf("Chapter 11: Arrival", title.replace("2", "12"), "Chapter 13: Exile")
            listed(storyAbc, *spelled.toTypedArray(), apart) shouldBe storyAbc
        }
    }

    /** Left out of the row at 2, its misspelled chapter would leave that row free to take the later namesake. */
    @Test
    fun `a title used again later keeps its own row past an earlier one spelled differently`() {
        fun reusedAfter(places: Int) =
            listOf(storyAbc[0], "Chapter 2: Quite Harbour", storyAbc[2]) + titles(4..places + 1) +
                "Chapter ${places + 2}: Quiet Harbour"
        fun trunk(places: Int) = storyAbc + titles(4..places + 1)

        listed(trunk(41), reusedAfter(41)) shouldBe trunk(41) + "Chapter 43: Quiet Harbour"
        // Nearer by, the source listing both shows they are two chapters, and the exact title pairs.
        foldedInto(trunk(40), reusedAfter(40)).getValue("Chapter 42: Quiet Harbour") shouldBe storyAbc[1]
    }

    /** What a chapter's exact title says outranks how close another one is, and the chapters after it follow. */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = [
            "Sect, Ruined! (Double-Length)|Sect, Ruined!",
            "Sect, Ruined!|Sect, Ruined! (Combined)",
            "Sword style|Sword Styles",
            "Negotiation, Hidden|Negotiations, Hidden",
            "Alive, Old Friends!|Alive, Old Friend!",
            "All Gather AtBarren Lands! Ll|All Gather At Barren Lands! II",
            "The Duel|The Duel (Continued)",
            "Arven|Arvens",
        ],
    )
    fun `an exact title joins past a close one its source lacks`(close: String, exact: String) {
        val trunk =
            listOf(
                "Chapter 9: Arrival",
                "Chapter 10: $close",
                "Chapter 11: $exact",
                "Chapter 12: Rain",
                "Chapter 13: Snow",
            )
        val titled = listOf("Chapter 9: Arrival", "Chapter 10: $exact", "Chapter 11: Rain", "Chapter 12: Snow")

        foldedInto(trunk, titled) shouldBe titled.zip(trunk - trunk[1]).toMap()
        // The chapters after it show only a number, which counts apart by then.
        val numbered = listOf(titled[0], titled[1], "Chapter 11", "Chapter 12")
        foldedInto(trunk, numbered) shouldBe titled.take(2).zip(trunk - trunk[1]).toMap()
    }

    /** The second source lacks 3 and counts on without it, so its 3 is another chapter than the first one's. */
    @Test
    fun `another spelling joins nothing where the sources count one apart`() {
        val trunk = listOf(
            "Chapter 1: Arrival",
            "Chapter 2: Shelter",
            "Chapter 3: The Marsh Warden",
            "Chapter 4: Homecoming",
            "Chapter 5: Exile",
        )
        val other = listOf(
            "Chapter 1: Arrival",
            "Chapter 2: Shelter",
            "Chapter 3: The Marsh Wardens",
            "Chapter 4: Exile",
        )

        foldedInto(trunk, other).keys shouldBe other.toSet() - "Chapter 3: The Marsh Wardens"
    }

    @Test
    fun `another spelling joins nothing after the last title both sources share`() {
        val trunk = listOf("Chapter 1: Arrival", "Chapter 2: The Marsh Warden", "Chapter 3: Exile")
        val other = listOf("Chapter 1: Arrival", "Chapter 2: The Marsh Wardens")

        foldedInto(trunk, other).keys shouldBe setOf("Chapter 1: Arrival")
        // A shared title listed out of order, behind the run, closes nothing either.
        foldedInto(listOf("Chapter 0: Prelude") + trunk, listOf("Chapter 1: Arrival", other[1], "Chapter 0: Prelude"))
            .keys shouldBe setOf("Chapter 1: Arrival", "Chapter 0: Prelude")
    }

    /** One source may lack a chapter and have another, so both ends agree and its number is still the neighbour's. */
    @ParameterizedTest
    @ValueSource(ints = [2, 3, 5, 6])
    fun `another spelling joins nothing where a chapter up to two places away is as close`(place: Int) {
        val ends = mapOf(1 to "Arrival", 7 to "Exile")
        fun list(filler: String, titles: Map<Int, String>) =
            (1..7).map { "Chapter $it: ${(ends + titles)[it] ?: "$filler $it"}" }
        val near = list("Rain", mapOf(4 to "The Marsh Warden", place to "The Marsh Wardenn"))
        val other = list("Snow", mapOf(4 to "The Marsh Wardens"))

        foldedInto(near, other).keys shouldBe setOf(other.first(), other.last())
        foldedInto(other, near).keys shouldBe setOf(other.first(), other.last())
    }

    @Test
    fun `another spelling joins nothing where a source of the group lists both titles`() {
        val both = listOf("Chapter 1: Arrival", "Chapter 2: The Guard", "Chapter 3: The Guards", "Chapter 4: Exile")
        val sources = listOf(
            listOf("Chapter 1: Arrival", "Chapter 2: The Guard", "Chapter 3: Exile"),
            listOf("Chapter 1: Arrival", "Chapter 2: The Guards", "Chapter 3: Exile"),
            both,
        )

        foldedInto(sources[0], sources[1], third = both).keys shouldBe setOf("Chapter 1: Arrival", "Chapter 3: Exile")
        listed(*sources.toTypedArray()).map { it.substringAfter(": ") }.sorted() shouldBe
            both.map { it.substringAfter(": ") }.sorted()
    }

    /** Whether one row holds both copies, each given as its source's place in [sources] and its name. */
    private fun shareRow(
        sources: List<List<String>>,
        ranking: List<Int>,
        a: IndexedValue<String>,
        b: IndexedValue<String>,
    ): Boolean {
        val lists = sources.mapIndexed { index, names -> chapters(index + 1L, names) }
        val units = NovelChapterAggregation.merge(
            lists.withIndex().associate { (index, list) -> index + 1L to list },
            memberRanking = ranking.map { it + 1L },
        ).units.associate { it.chapterId to it.unit }
        fun rowOf(copy: IndexedValue<String>) =
            units.getValue(lists[copy.index].first { it.name == copy.value }.id)
        return rowOf(a) == rowOf(b)
    }

    private fun rankings(sources: List<Int>): List<List<Int>> =
        if (sources.isEmpty()) {
            listOf(sources)
        } else {
            sources.flatMap { first -> rankings(sources - first).map { listOf(first) + it } }
        }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "Arrival|The Guard|The Guards|Exile",
            "Vol. 1 Chapter 1: Arrival|Vol. 1 Chapter 2: The Guard|Vol. 1 Chapter 3: Exile|" +
                "Vol. 2 Chapter 1: Dawn|Vol. 2 Chapter 2: The Guards|Vol. 2 Chapter 3: Dusk",
        ],
    )
    fun `a source listing both titles keeps them apart though it shows no two numbers`(both: String) {
        val (guard, guards) = listOf("Guard", "Guards")
            .map { listOf("Chapter 1: Arrival", "Chapter 2: The $it", "Chapter 3: Exile") }
        val sources = listOf(guard, guards, both.split('|'))

        rankings(sources.indices.toList()).filter {
            shareRow(sources, it, IndexedValue(0, guard[1]), IndexedValue(1, guards[1]))
        } shouldBe emptyList()
    }

    /** The middle spelling is close to both, and only the last source says those are two chapters. */
    @Test
    fun `a spelling close to two known chapters does not put them on one row`() {
        val spelled = listOf("Prince", "Princes", "Princess")
            .map { listOf("Chapter 1: Arrival", "Chapter 2: The $it", "Chapter 3: Exile") }
        val both = listOf("Chapter 1: Arrival", "Chapter 2: The Prince", "Chapter 3: The Princess", "Chapter 4: Exile")
        val sources = spelled + listOf(both)

        rankings(sources.indices.toList()).filter {
            shareRow(sources, it, IndexedValue(0, spelled[0][1]), IndexedValue(2, spelled[2][1]))
        } shouldBe emptyList()
    }

    @Test
    fun `a source listing a chapter twice in two spellings does not keep them apart`() {
        val twice = listOf(storyAbc[0], "Chapter 2: Quite Harbour", storyAbc[1], storyAbc[2])

        foldedInto(storyAbc, listOf(storyAbc[0], "Chapter 2: Quite Harbour", storyAbc[2]), third = twice)
            .getValue("Chapter 2: Quite Harbour") shouldBe storyAbc[1]
    }

    @Test
    fun `another spelling joins nothing in another volume`() {
        val trunk = storyAbc.map { "Volume 1 $it" }
        val other = listOf("Volume 1 ${storyAbc[0]}", "Volume 2 Chapter 2: Quite Harbour", "Volume 1 ${storyAbc[2]}")

        foldedInto(trunk, other).keys shouldBe setOf(other[0], other[2])
    }

    @Test
    fun `a chapter kept separate is not joined under another spelling`() {
        val other = listOf(storyAbc[0], "Chapter 2: Quite Harbour", storyAbc[2])

        foldedInto(storyAbc, other, marks = mapOf(other[1] to CopyMark.KeepSeparate)).keys shouldBe
            setOf(other[0], other[2])
        foldedInto(storyAbc, other, marks = mapOf(storyAbc[1] to CopyMark.KeepSeparate)).keys shouldBe
            setOf(other[0], other[2])
    }

    @Test
    fun `chapters marked the same share a row whatever their spelling is close to`() {
        val same = CopyMark.Group(1L)
        val other = listOf(storyAbc[0], "Chapter 2: Quite Harbour", storyAbc[2])

        foldedInto(storyAbc, other, marks = mapOf(other[1] to same, storyAbc[0] to same))
            .getValue(other[1]) shouldBe storyAbc[0]
    }

    @Test
    fun `another spelling is matched at the number the user corrected`() {
        val other = listOf(storyAbc[0], "Chapter 9: Quite Harbour", storyAbc[2])

        foldedInto(storyAbc, other).keys shouldBe setOf(other[0], other[2])
        foldedInto(storyAbc, other, corrections = mapOf(other[1] to 2.0)).getValue(other[1]) shouldBe storyAbc[1]
    }
}
