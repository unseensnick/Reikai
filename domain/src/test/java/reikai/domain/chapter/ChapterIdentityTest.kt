package reikai.domain.chapter

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource

class ChapterIdentityTest {
    @Test
    fun `an archive and its reversal leave the latest address with its original owner`() {
        val first = ChapterPosition("/1", "Chapter 1", 1.0)
        val latest = ChapterPosition("/latest", "Chapter 2", 2.0)
        val archived = ChapterPosition("/2", "Chapter 2", 2.0)
        val expanded = listOf(first, archived, ChapterPosition("/latest", "Chapter 3", 3.0))

        val original = listOf(first, latest)
        val newest = expanded.last()
        matchChapters(original, expanded).pairs shouldBe mapOf(first to first, latest to newest)
        matchChapters(expanded, original).pairs shouldBe mapOf(first to first, newest to latest)
        matchChapters(listOf(first, archived, latest), expanded).pairs shouldBe
            mapOf(first to first, archived to archived, latest to newest)
    }

    @Test
    fun `a correction overrides an inferred extra but keeps confirmed coverage`() {
        val corrected = ChapterIdentity("Special 8", 5.0, ChapterMatch(corrected = true))
        corrected.compatible(ChapterIdentity("Chapter 5", 5.0, ChapterMatch.Empty)) shouldBe true
        corrected.compatible(ChapterIdentity("Chapter 5", 5.0, ChapterMatch(coverage = "5:5:1:2"))) shouldBe false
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
    fun `one numbered subtitle or local episode does not veto a chapter match`(name: String, bare: String, n: Double) {
        val candidates = ChapterCandidates(listOf(name, bare), { n }, { it }, { ChapterMatch.Empty })
        candidates.compatible(name, bare, title = false) shouldBe true
    }

    @ParameterizedTest
    @CsvSource(
        "Том 1. Глава 5,Том 2. Глава 5,5",
        "[S2] Ep. 5 (ch. 85a),Chapter 85,85",
        "[S2] Ep. 5 (ch. 85),Chapter 5,5",
        "Chapter 512: The Fight (1),Chapter 512: The Fight (2),512",
        "Chapter 512: The Fight (1/2),Chapter 512,512",
        "Chapter 512: The Fight Part 2,Chapter 512,512",
        "Epilogue,Illustrations,6",
    )
    fun `different editions and installments keep their distinctions`(name: String, other: String, n: Double) {
        val candidates = ChapterCandidates(listOf(name, other), { n }, { it }, { ChapterMatch.Empty })
        candidates.compatible(name, other, title = false) shouldBe false
    }

    @Test
    fun `an episode number cannot replace explicit source numbering`() {
        val episode = ChapterIdentity("[S2] Ep. 5 (ch. 85)", 85.0, ChapterMatch(exactNumber = "5"))
        episode.compatible(ChapterIdentity("Chapter 85", 85.0, ChapterMatch.Empty)) shouldBe false
    }

    private data class Release(val volume: String?, val key: String? = null, val language: String? = null)

    @Test
    fun `the candidate limit is inclusive and rejected buckets do not parse their labels`() {
        for (size in listOf(128, 129, 10_000)) {
            val chapters = List(size) { Release(it.toString()) }
            var parsed = 0
            val candidates = ChapterCandidates(
                chapters,
                { 1.0 },
                {
                    parsed++
                    "Vol. ${it.volume} Chapter 1"
                },
                { ChapterMatch.Empty },
            )
            val allowed = size <= 128
            chapters.all { candidates.eligible(it) == allowed } shouldBe true
            parsed shouldBe if (allowed) size else 0
        }
    }

    @Test
    fun `oversized titles can still disprove a match using the same number`() {
        val bare = Release(null, "a")
        val one = Release("1", "a", "en")
        val other = List(129) { Release("2", "b", "fr") }
        for (rows in listOf(other + one + bare, listOf(one, bare) + other)) {
            val index = ChapterCandidates(
                rows,
                { 5.0 },
                { "Chapter 5" },
                { ChapterMatch(volume = it.volume, language = it.language) },
                Release::key,
            )
            index.eligible(one) shouldBe true
            index.eligible(other.first()) shouldBe false
            index.eligible(bare) shouldBe false
            index.compatible(one, bare, title = true) shouldBe false
        }
    }

    @Test
    fun `a different title can depend on evidence in a rejected numeric bucket`() {
        val bare = Release(null, "title")
        val two = Release("2", "title")
        val rows = List(129) { Release("1") } + bare + two
        val index = ChapterCandidates(
            rows,
            { 5.0 },
            { "Chapter 5" },
            { ChapterMatch(volume = it.volume) },
            Release::key,
        )
        index.eligible(two) shouldBe true
        index.eligible(bare) shouldBe false
    }

    @ParameterizedTest
    @CsvSource(
        "1.5a,1.5b,1.5",
        "19a,19.1,19.1",
        "5 (1),5 (2),5",
        "5 part 1,5 part 2,5",
    )
    fun `translator differences cannot override conflicting labels`(a: String, b: String, number: Double) {
        listOf(a, b).chapterCopySets({ number }, { "Chapter $it" }, { it }, { 0L }, { null }).size shouldBe 2
    }

    @ParameterizedTest
    @CsvSource(
        "Chapter 0012,12",
        "Ch.12,12",
        "EPISODE: 12!,12",
        "Chapter 12.5a,",
        "Chapter 12-14,",
        "Chapter 12 (2),",
        "Volume 2 Chapter 12,",
        "Chapter 12 Extra,",
        "12,",
    )
    fun `only unambiguous whole chapter labels can bypass the full parser`(name: String, expected: Double?) {
        plainChapterNumber(name) shouldBe expected
    }

    @Test
    fun `identical text does not override a different correction or source language`() {
        val first = Release(null, language = "en")
        val translated = Release(null, language = "fr")
        val renumbered = Release(null, language = "en")
        val index = ChapterCandidates(
            listOf(first, translated, first, renumbered),
            { if (it === renumbered) 3.0 else 2.0 },
            { "Chapter 1" },
            { ChapterMatch(language = it.language, corrected = true) },
        )
        index.compatible(first, renumbered, title = true) shouldBe false
        index.compatible(first, translated, title = true) shouldBe false
    }

    @Test
    fun `a saved numeric prefix cannot erase the exact suffix still present in a name`() {
        val restored = ChapterMatch(exactNumber = "1.5")
        val a = ChapterIdentity("Chapter 1.5a", 1.5, restored)
        val b = ChapterIdentity("Chapter 1.5b", 1.5, restored)
        a.compatible(b, titleAnchor = true) shouldBe false
    }

    @ParameterizedTest
    @CsvSource(
        "Group 2 Chapter 1.5a,Group 2 Chapter 1.5b,false",
        "Group 2 Chapter 1.5a,Group 2 Chapter 1.5b,true",
        "Group #2 Ch. 1.5a,Group #2 Ch. 1.5b,false",
        "Group #2 Chapter #1.5a,Group #2 Chapter #1.5b,true",
        "Group 2 Ep. 1.5a,Group 2 Ep. 1.5b,false",
        "Group 2 Chap 1.5a,Group 2 Chap 1.5b,false",
        "Group 2 Ch 1.5a,Group 2 Ch 1.5b,false",
        "Group 2: Chapter # 1.5a,Group 2: Chapter # 1.5b,false",
        "Group 2 Episode: 1.5a,Group 2 Episode: 1.5b,false",
    )
    fun `a prefix or correction cannot hide distinct written suffixes`(a: String, b: String, corrected: Boolean) {
        val facts = ChapterMatch(corrected = corrected)
        val first = ChapterIdentity(a, 1.5, facts)
        val second = ChapterIdentity(b, 1.5, facts)
        first.compatible(second, titleAnchor = true) shouldBe false
    }

    @Test
    fun `a repeated chapter label supplies no volume`() {
        ChapterIdentity("5 Chapter 5", 5.0, ChapterMatch.Empty).volume shouldBe null
    }

    @ParameterizedTest
    @CsvSource("Vol 1 Ch 5,Vol 2 Ch 5", "01 - Ch. 5,02 - Ch. 5")
    fun `bare number between volumes stays unpaired for every source order`(one: String, two: String) {
        val names = listOf(one, two, "Ch 5")
        for (first in names) {
            val rest = names - first
            for (order in listOf(rest, rest.reversed())) {
                (listOf(first) + order).chapterCopySets({ 5.0 }, { it }, { it }, { 0L }, { null }).size shouldBe 3
            }
        }
    }

    @Test
    fun `a symbol after a title is not part of it unless the title is only symbols`() {
        releaseTitle("chapter 1: dawn 🔒") shouldBe "dawn"
        releaseTitle("chapter 1: dawn! ★") shouldBe "dawn"
        releaseTitle("chapter 1: ♥") shouldBe "♥"
    }
}
