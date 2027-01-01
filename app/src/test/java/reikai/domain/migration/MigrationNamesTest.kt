package reikai.domain.migration

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import reikai.domain.chapter.ChapterLanguage
import reikai.domain.chapter.ChapterMatch
import kotlin.time.Instant

/** Lists exported from real sources, cut to the rows that went wrong, with the source's own numbers known or not. */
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

    @ParameterizedTest
    @CsvSource("false,Episode", "true,Episode", "false,Chapter", "true,Chapter")
    fun `a first season without a label carries beside two that have one`(novel: Boolean, word: String) {
        val names = listOf("$word 1", "$word 2", "[S2] $word 1", "[S2] $word 2", "[S3] $word 1", "[S3] $word 2")
        val numbers = listOf(1.0, 2.0, 1.0, 2.0, 1.0, 2.0)
        val from = list(1, "en", novel, *names.mapIndexed { i, it -> Row(it, numbers[i], true, true) }.toTypedArray())
        val to = list(11, "en", novel, *names.mapIndexed { i, it -> Row(it, numbers[i]) }.toTypedArray())

        carried(from, to) shouldBe List(6) { "$it read marked" }
        // Only the first season is read, and the new source has both: none of it may reach the second.
        carried(from.take(2), to.take(4)) shouldBe listOf("0 read marked", "1 read marked", "null - -", "null - -")
    }

    @ParameterizedTest
    @CsvSource("false", "true")
    fun `a title carries to the same title that also writes its number`(novel: Boolean) {
        val from = list(1, "en", novel, Row("The Bridge", 5.0, read = true), Row("The Storm", 6.0, bookmark = true))
        val to = list(11, "en", novel, Row("Chapter 5: The Bridge", 5.0), Row("Chapter 6: The storm", 6.0))
        val shifted = list(21, "en", novel, Row("Chapter 7: The Bridge", 7.0), Row("Chapter 8: The Storm", 8.0))

        carried(from, to) shouldBe listOf("0 read -", "1 - marked")
        carried(from, shifted) shouldBe listOf("null - -", "null - -")
    }

    @ParameterizedTest
    @CsvSource("false", "true")
    fun `a second upload with a lock beside its title is read too`(novel: Boolean) {
        val from = list(1, "en", novel, Row("Chapter 1: Dawn", 1.0, read = true), Row("Chapter 2: Rain", 2.0))
        val to = list(
            11,
            "en",
            novel,
            Row("Chapter 1: Dawn", 1.0),
            Row("Chapter 1: Dawn 🔒", 1.0),
            Row("Chapter 2: Rain", 2.0),
        )

        carried(from, to).take(2) shouldBe listOf("0 read -", "null read -")
    }

    private fun upload(id: Long, number: Int, fetched: Long, read: Boolean = false) = MigrationChapter(
        id, "/$id", "Chapter $number: Dawn $number", number.toDouble(), ChapterMatch.Empty, read, bookmark = false,
        Instant.fromEpochMilliseconds(fetched), emptyList(), "en",
    )

    /** An unavailable upload can be the read one, but what was marked by hand is on the one the series shows. */
    @Test
    fun `of two uploads of a chapter the listed one is carried`() {
        val old = upload(1, 1, fetched = 5, read = true)
        val listed = upload(2, 1, fetched = 6)
        val target = upload(11, 1, fetched = 9)

        for (order in listOf(listOf(old, listed), listOf(listed, old))) {
            val carried = matchedSourceChapters(order, listOf(target), listed = setOf(2L)).single()

            (carried.from.id to carried.read) shouldBe (2L to true)
        }
    }

    /** Each new upload is as old as the chapter it repeats, unless that one was hidden, or it would come back shown. */
    @Test
    fun `a further upload takes the age of a shown chapter only`() {
        val from = listOf(upload(1, 1, fetched = 5, read = true), upload(2, 2, fetched = 5))
        val to = listOf(upload(11, 1, fetched = 9), upload(12, 1, fetched = 9), upload(13, 2, fetched = 9))
        fun age(hidden: Set<String>) = matchedSourceChapters(from, to, hidden = { it in hidden })
            .single { it.to.id == 12L }

        age(emptySet()).dateFetch shouldBe Instant.fromEpochMilliseconds(5)
        age(setOf("/1")).dateFetch shouldBe Instant.fromEpochMilliseconds(9)
        age(setOf("/1")).read shouldBe true
    }
}
