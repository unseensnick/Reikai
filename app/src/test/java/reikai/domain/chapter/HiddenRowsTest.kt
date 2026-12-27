package reikai.domain.chapter

import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import reikai.domain.merge.ChapterUnit
import reikai.domain.merge.MergeScope
import reikai.domain.novel.hiddenRows
import reikai.domain.novel.model.Novel
import reikai.domain.novel.model.NovelChapter
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.manga.model.Manga
import java.io.File
import kotlin.time.Instant

/**
 * What each way of hiding, joining and arriving leaves on the merged list, for both types. A row's copies are listed
 * best first, each with the time it was fetched: "a:1" is a copy the user did not hide, "a:1!5" one hidden under All
 * at 5, "a:1!" one hidden with no time stored, "b:1+9" one whose entry joined the library at 9, and "-" marks one an
 * excluded scanlator keeps out.
 */
class HiddenRowsTest {

    @ParameterizedTest(name = "{0}")
    @CsvSource(
        delimiter = '|',
        value = [
            "a hidden row joined to an older seen one, hidden first | a:1!5 b:1        | shown",
            "a hidden row joined to an older seen one, seen first   | a:1 b:1!5        | shown",
            "one of three joined rows was hidden                    | a:1!5 b:1 c:1    | shown",
            "two of three joined rows were hidden                   | a:1!5 b:1!5 c:1  | shown",
            "two hidden rows joined, or one restitched as it was    | a:1!5 b:1!5      | hidden",
            "two rows hidden at different times                     | a:1!5 b:7!9      | hidden",
            "a copy seen between two hides                          | a:1!5 b:1!9 c:7  | shown",
            "a hidden row's half after it splits                    | b:1!5            | hidden",
            "two seen rows joined                                   | a:1 b:1          | shown",
            "a new copy arrives                                     | a:1!5 b:9        | hidden",
            "a new copy arrives and leads                           | b:9 a:1!5        | hidden",
            "a new copy brings a hidden and a seen row together     | a:1!5 c:9 b:1    | shown",
            "a copy fetched as the row was hidden                   | a:1!5 b:5        | shown",
            "an excluded copy comes back into view                  | a:1!5 b:1        | shown",
            "an excluded copy was not there to see                  | a:1!5 -b:1       | hidden",
            "the hidden copy is excluded, a seen one is left        | -a:1!5 b:1       | shown",
            "the hidden copy is excluded, a later one is left       | -a:1!5 b:9       | shown",
            "a library entry merged in, fetched before the hide     | a:1!5 b:2        | shown",
            "an entry added after the hide, then merged in          | a:1!5 b:8        | hidden",
            "an entry fetched before the hide, added after it       | a:1!5 b:2+8      | hidden",
            "an entry added again before the hide, then merged in   | a:1!5 b:2+4      | shown",
            "a site replaced a seen copy, keeping its number        | a:1!5 c:1        | shown",
            "a site changed the url and the number                  | a:1!5 c:9        | hidden",
            "an imported copy with no fetch time                    | a:1!5 b:0        | shown",
            "a hide under the leading source's chip                 | a:1! b:1         | hidden",
            "a hide under another source's chip                     | a:1 b:1!         | shown",
            "an older version's hide of the row's copy              | a:1! b:1         | hidden",
            "an older version's hide, then a new copy leads         | b:9 a:1!         | shown",
            "a chip's hide beside one under All                     | b:1! a:1!5       | hidden",
            // The documented limits
            "a later copy seen as its own row, then joined          | a:1!5 b:9        | hidden",
            "an older version's hide of one of two joined rows      | a:1! b:1         | hidden",
            "the clock was behind at the hide, then a join          | a:5!2 b:5        | hidden",
            "the clock was ahead at the hide, then a new copy       | a:1!99 b:9       | shown",
        ],
    )
    @Suppress("UNUSED_PARAMETER") // The runner names the case by it
    fun `a merged row is hidden or shown`(case: String, row: String, expected: String) {
        val copies = row.split(' ').map(::Copy)
        val hidden = copies.fold(emptySet<String>()) { set, copy -> copy.hiddenIn(set) }

        listOf(MANGA, NOVEL).forEach { type ->
            withClue(type.name) {
                type.answers(hidden, MergeScope.Group, copies) shouldBe
                    copies.filter { it.isListed }.map { expected == "hidden" }
            }
        }
    }

    @Test
    fun `in source scope each copy answers for itself`() {
        val copies = listOf("a:1!5", "b:9", "c:1!").map(::Copy)
        val hidden = copies.fold(emptySet<String>()) { set, copy -> copy.hiddenIn(set) }

        listOf(MANGA, NOVEL).forEach {
            it.answers(hidden, MergeScope.Source, copies) shouldBe listOf(true, false, true)
        }
    }

    @Test
    fun `a chapter outside the stitch answers for itself`() {
        val alone = Copy("a:1!5")
        val isHidden = alone.hiddenIn(emptySet()).hiddenRows(
            MergeScope.Group,
            listOf(alone),
            listOf(ChapterUnit(99L, 0, 0)),
            { it.id },
            { it.key },
        ) { it.fetched }

        isHidden(alone) shouldBe true
    }

    @Test
    fun `unhiding takes a chapter's time with it`() {
        emptySet<String>().hiding(setOf("s|a", "s|b"), at(5)).unhiding(setOf("s|a")) shouldBe
            emptySet<String>().hiding(setOf("s|b"), at(5))
    }

    @Test
    fun `hiding a chapter again keeps only the later time`() {
        emptySet<String>().hiding(setOf("s|a"), at(5)).hiding(setOf("s|a"), at(9)) shouldBe setOf("s|a", "at:9|s|a")
    }

    @Test
    fun `a time left behind by an older version's unhide hides nothing`() {
        val copies = listOf("a:1", "b:1!").map(::Copy)

        MANGA.answers(setOf("1|/b", "at:5|1|/a"), MergeScope.Group, copies.reversed()) shouldBe listOf(true, true)
        MANGA.answers(setOf("at:5|1|/a"), MergeScope.Group, copies) shouldBe listOf(false, false)
    }

    /** A new reader of the set lands here: it asks [hiddenRows], since a copy's own key does not say what a row is. */
    @Test
    fun `no file reads the hidden set past the shared rule`() {
        val sources = File("src/main/java").walkTopDown().filter { it.extension == "kt" }.associateBy({ it.name }) {
            it.readText()
        }

        sources.filterValues { "hiddenChapters()" in it }.keys shouldBe setOf(
            "GetNextNovelChapter.kt",
            "HiddenChapterCarry.kt",
            "LibraryViewModel.kt",
            "MangaLibraryRows.kt",
            "MangaPreferences.kt",
            "MangaRecentsAdapter.kt",
            "MangaViewModel.kt",
            "MovedChapterCarry.kt",
            "NovelDetailsViewModel.kt",
            "NovelPreferences.kt",
            "NovelRecentsAdapter.kt",
            "ReaderViewModel.kt",
        )
        sources.filterValues { Regex("""[hH]idden(Chapter)?Key\([^\n]*\) !?in """) in it }.keys shouldBe emptySet()
    }

    private class Copy(text: String) {
        val isListed = !text.startsWith("-")
        private val name = text.removePrefix("-").first()
        private val hide = text.substringAfter('!', missingDelimiterValue = "none")
        val id = name.code.toLong()
        val url = "/$name"
        val key = "1|$url"
        val fetched = at(text.substringAfter(':').substringBefore('!').substringBefore('+').toLong())

        /** When its entry joined the library, long before unless the row says. */
        val added = at(text.substringAfter('+', missingDelimiterValue = "0").toLong())

        fun hiddenIn(set: Set<String>) =
            if (hide == "none") set else set.hiding(setOf(key), hide.toLongOrNull()?.let(::at))
    }

    private class Type(
        val name: String,
        val rule: (Set<String>, MergeScope, List<Copy>, List<ChapterUnit>) -> List<Boolean>,
    ) {
        fun answers(hidden: Set<String>, scope: MergeScope, row: List<Copy>) = rule(
            hidden,
            scope,
            row.filter { it.isListed },
            row.mapIndexed { order, copy -> ChapterUnit(copy.id, 0, order) },
        )
    }

    private companion object {
        fun at(millis: Long) = Instant.fromEpochMilliseconds(millis)

        val MANGA = Type("manga") { hidden, scope, copies, stitch ->
            val owners = copies.associate {
                it.id to Manga.create().copy(id = it.id, source = 1L, favoriteAt = it.added)
            }
            val rows = copies.map {
                Chapter.create().copy(id = it.id, mangaId = it.id, url = it.url, dateFetch = it.fetched)
            }
            rows.map(hidden.hiddenRows(scope, rows, stitch) { owners[it.mangaId] })
        }

        val NOVEL = Type("novels") { hidden, scope, copies, stitch ->
            val owners = copies.associate {
                it.id to Novel.create().copy(id = it.id, source = "1", favoriteAt = it.added)
            }
            val rows = copies.map {
                NovelChapter(
                    id = it.id,
                    novelId = it.id,
                    url = it.url,
                    name = it.url,
                    read = false,
                    bookmark = false,
                    lastTextProgress = 0L,
                    chapterNumber = 1.0,
                    sourceOrder = 0L,
                    dateFetch = it.fetched,
                    dateUpload = null,
                    page = "",
                )
            }
            rows.map(hidden.hiddenRows(scope, rows, stitch) { owners[it.novelId] })
        }
    }
}
