package reikai.domain.migration

import io.kotest.matchers.shouldBe
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import reikai.domain.chapter.ChapterLanguage
import reikai.domain.chapter.ChapterMatch
import kotlin.time.Instant

/** Lists exported from real sources, cut to the rows that went wrong. Only a novel keeps its supplied number. */
class MigrationNamesTest {

    private class Row(val name: String, val number: Double, val read: Boolean = false, val bookmark: Boolean = false)

    private fun list(firstId: Long, language: String, novel: Boolean, vararg rows: Row) = rows.mapIndexed { i, row ->
        MigrationChapter(
            firstId + i, "/${firstId + i}", row.name, row.number, ChapterMatch.Empty, row.read, row.bookmark,
            Instant.fromEpochMilliseconds(0), emptyList(), ChapterLanguage(language).code, row.number.takeIf { novel },
        )
    }

    private fun carried(from: List<MigrationChapter>, to: List<MigrationChapter>): List<String> {
        val matches = matchedSourceChapters(from, to).associateBy { it.to }
        return to.map { chapter ->
            val match = matches[chapter]
            val owner = match?.takeUnless { it.readOnly }?.from?.let(from::indexOf)
            "$owner ${if (match?.read == true) "read" else "-"} ${if (match?.bookmark == true) "marked" else "-"}"
        }
    }

    @ParameterizedTest
    @CsvSource("false,ja,ja", "true,ja,ja", "true,ja,jp", "true,ja,zh", "false,ja,zh")
    fun `a prologue keeps its own marks when the new source counts it as 1`(novel: Boolean, old: String, new: String) {
        val names = listOf(
            "プロローグ　今度こそ、悠々自適に",
            "第一章　道楽王子の転生 - 第1話　王子の食事",
            "第一章　道楽王子の転生 - 第2話　豪快なる国王",
            "第一章　道楽王子の転生 - 第3話　道楽王子の懐事情",
        )
        val from = list(
            1,
            old,
            novel,
            Row(names[0], -1.0, bookmark = true),
            Row(names[1], 1.0, read = true),
            Row(names[2], 2.0),
            Row(names[3], 3.0),
        )
        val to = list(11, new, novel, *names.mapIndexed { i, name -> Row(name, i + 1.0) }.toTypedArray())

        carried(from, to) shouldBe listOf("0 - marked", "1 read -", "2 - -", "3 - -")
    }

    @ParameterizedTest
    @CsvSource("false", "true")
    fun `a title that is a number never takes that chapter's marks`(novel: Boolean) {
        val rows = arrayOf(
            Row("4: Landscape (sketch)", 4.0, read = true),
            Row("342: 1337: Part 2", 342.0),
            Row("343: 1337: Part 3", 343.0),
            Row("1337: Hack", 1337.0, read = true),
            Row("1858: 4th of July", 1858.0, bookmark = true),
        )
        val to = list(11, "en", novel, *rows.map { Row(it.name, it.number) }.toTypedArray())

        carried(list(1, "en", novel, *rows), to) shouldBe
            listOf("0 read -", "1 - -", "2 - -", "3 read -", "4 - marked")
    }

    @ParameterizedTest
    @CsvSource("false", "true")
    fun `an unsure name moves only to the same name`(novel: Boolean) {
        val from = list(1, "ja", novel, Row("1-2.Dream", 1.0, read = true), Row("1.20 R", 1.2, read = true))
        val to = list(
            11,
            "ja",
            novel,
            Row("1-1.Dawn", 1.0),
            Row("1-2.Dream", 2.0),
            Row("1.20", 1.2),
            Row("1.20 R", 1.3),
        )

        carried(from, to) shouldBe listOf("null - -", "0 read -", "null - -", "1 read -")
    }
}
