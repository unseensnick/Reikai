package reikai.domain.chapter

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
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
}
