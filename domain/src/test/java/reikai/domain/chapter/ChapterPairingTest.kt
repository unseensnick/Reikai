package reikai.domain.chapter

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource

/** Which chapters keep their owner when a source changes its links and leaves the names alone. */
class ChapterPairingTest {

    private fun row(url: String, name: String, number: Int) = ChapterPosition(url, name, number.toDouble())

    private fun moved(before: List<ChapterPosition>, after: List<ChapterPosition>) =
        matchChapters(before, after).pairs.count { (old, new) -> old.name == new.name }

    @ParameterizedTest
    @ValueSource(strings = ["Vol.%d Ch.%d - Dawn", "Vol.%d Ch.%d - The Final Chapter, Part 2", "S%d Ch.%d (Part 2)"])
    fun `a link may start showing the volume and part both names already say`(name: String) {
        val names = (1..12).map { name.format((it + 3) / 4, it) }
        val before = names.mapIndexed { i, it -> row("/id/${900 + i}", it, i + 1) }
        val after = names.mapIndexed { i, it ->
            row("/kaguya/" + it.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-'), it, i + 1)
        }

        moved(before, after) shouldBe 12
        moved(after, before) shouldBe 12
    }

    @Test
    fun `a link that shows another volume than the names is refused`() {
        val before = (1..4).map { row("/id/$it", "Vol.1 Ch.$it", it) }
        val after = (1..4).map { row("/x/vol-${if (it > 2) 3 else 2}/$it", "Vol.1 Ch.$it", it) }

        moved(before, after) shouldBe 0
    }

    @Test
    fun `one odd row does not make the series' own slug an edition`() {
        val old = (1..20).map { row("/jojo-part-2/ch-$it", "Chapter $it", it) }
        val new = (1..20).map { row("/b/777/$it", "Chapter $it", it) }

        moved(old + row("/notice/1", "Notice", -1), new) shouldBe 20
        moved(old, new.dropLast(1) + old.last()) shouldBe 20
    }

    @Test
    fun `a season beside the same chapters without one stays an edition`() {
        val old = (1..3).map { row("/ch-$it", "Chapter $it", it) } +
            (1..5).map { row("/season-2/ch-$it", "Chapter $it", it + 3) }
        val new = (1..5).map { row("/new/$it", "Chapter $it", it) }

        matchChapters(old, new).pairs.keys.filter { "season" in it.url } shouldBe emptyList()
    }

    @ParameterizedTest
    @ValueSource(strings = ["Книга 1 Глава %d Имя%d", "第1部 第%d話 title%d"])
    fun `names that all open with one book or part number still pair`(name: String) {
        val names = (1..30).map { name.format(it, it) }
        val before = names.mapIndexed { i, it -> row("/old/c/${i + 1}", it, i + 1) }
        val after = names.mapIndexed { i, it -> row("/new/c/${i + 1}", it, i + 1) }

        moved(before, after) shouldBe 30
    }

    /** A site that starts crediting its groups replaces the one upload you read with one per group. */
    @Test
    fun `a chapter replaced by two uploads is a copy of both`() {
        val before = listOf(row("/a/1", "Chapter 1", 1), row("/a/2", "Chapter 2", 2))
        val after = listOf(before[0], row("/b/2-x", "Chapter 2", 2), row("/b/2-y", "Chapter 2", 2))

        val pairing = matchChapters(before, after)

        pairing.copies.mapKeys { it.key.url }.mapValues { (_, old) -> old.map { it.url } } shouldBe
            mapOf("/b/2-x" to listOf("/a/2"), "/b/2-y" to listOf("/a/2"))
    }

    /** The other chapters share only numbers, so this is a new season that also opens with "Prologue". */
    @Test
    fun `two uploads at a path given to other chapters are no copies`() {
        val before = listOf(row("/a/1", "Chapter 1: Prologue", 1), row("/a/2", "Chapter 2: Return", 2))
        val after = listOf(
            row("/b/1-x", "Chapter 1: Prologue", 1),
            row("/b/1-y", "Chapter 1: Prologue", 1),
            row("/b/2", "Chapter 2: Winter", 2),
        )

        matchChapters(before, after).copies shouldBe emptyMap()
    }

    /** Book two's own, still listed, shows the name belongs to more than one chapter. */
    @Test
    fun `a prologue another book still lists does not move to a new one`() {
        val one = row("/book-a/prologue", "Prologue", -1)
        val two = row("/book-b/prologue", "Prologue", -1)
        val three = row("/book-c/prologue", "Prologue", -1)

        matchChapters(listOf(one, two), listOf(two, three)).pairs.keys.map { it.url } shouldBe listOf(two.url)
    }

    @Test
    fun `a prologue listed once still moves with its link`() {
        val before = listOf(row("/a/prologue", "Prologue", -1), row("/a/1", "Chapter 1", 1))
        val after = listOf(row("/b/prologue", "Prologue", -1), before[1])

        matchChapters(before, after).pairs.size shouldBe 2
    }

    /** The bulk Link list starts ticked, so a bonus chapter must not stand in for the chapter of its number. */
    @Test
    fun `a bonus chapter is not offered for the chapter of the same number`() {
        val before = listOf(row("/a/5", "Chapter 5 - Dawn", 5))
        val bonus = listOf(row("/b/5", "Chapter 5 Extra", 5))
        val retitled = listOf(row("/b/5", "Chapter 5 - Aurora", 5))

        listOf(bonus, retitled).map { previewChapterLinks(before, it, "").pairs.size } shouldBe listOf(0, 1)
    }

    /** Chapter 2 went on to its new link, so the second 2 listed with it is a chapter of its own. */
    @Test
    fun `a number whose chapter was followed to its new link is announced`() {
        val before = listOf(row("/a/1", "Chapter 1 - Dawn", 1), row("/a/2", "Chapter 2 - Dusk", 2))
        val after = listOf(
            row("/b/1", "Chapter 1 - Dawn", 1),
            row("/b/2", "Chapter 2 - Dusk", 2),
            row("/b/2b", "Chapter 2 - Night", 2),
        )

        val pairing = matchChapters(before, after)

        pairing.pairs.size shouldBe 2
        pairing.uncertain.contains("/b/2b") shouldBe false
    }

    @ParameterizedTest
    @CsvSource("Devil's 3, false", "Devil’s 3, false", "S3 Ch.1, true", "S 3 Ch.1, true", "Season 3 Ch.1, true")
    fun `an s that ends a word names no season`(name: String, refuses: Boolean) {
        val season = ChapterPosition("/a", name, 1.0)
        val other = ChapterPosition("/b", "Season 1 " + name.substringAfter("Ch.", ""), 1.0)

        (season.season != null && other.season != null && season.season != other.season) shouldBe refuses
    }
}
