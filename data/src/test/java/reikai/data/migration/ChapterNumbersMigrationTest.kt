package reikai.data.migration

import app.cash.sqldelight.async.coroutines.await
import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import tachiyomi.data.Database
import tachiyomi.data.DatabaseBindings
import java.io.File

/** 98.sqm and 99.sqm over rows in the schema just before each, reached from the committed 43.db (database.md). */
class ChapterNumbersMigrationTest {

    private lateinit var file: File
    private lateinit var driver: JdbcSqliteDriver

    private suspend fun seed(before: Long, vararg rows: String) {
        file = File.createTempFile("chapter-numbers", ".db")
        File("src/main/sqldelight/43.db").copyTo(file, overwrite = true)
        driver = JdbcSqliteDriver("jdbc:sqlite:${file.absolutePath}")
        DatabaseBindings.providesDatabase(driver).transaction {
            Database.Schema.migrate(driver, 43, before).await()
        }
        rows.forEach { driver.execute(null, it, 0).await() }
    }

    @AfterEach
    fun tearDown() {
        driver.close()
        file.delete()
    }

    @Test
    fun `a novel's source number is forgotten only where it may be a guess`() = runTest {
        seed(
            98,
            NOVEL,
            "INSERT INTO novel_chapters(_id, novel_id, url, name, read, bookmark, last_text_progress, " +
                "chapter_number, raw_chapter_number, source_order, date_fetch) VALUES " +
                "(1, 1, '/guess', 'a', 1, 1, 40, 5.5, 5.5, 1, 9), " +
                // The source gave none, its number was corrected by hand, and one nobody knew
                "(2, 1, '/none', 'b', 0, 0, 0, -1, -1, 2, 9), (3, 1, '/numbered', 'c', 0, 0, 0, 7, -1, 3, 9), " +
                "(4, 1, '/corrected', 'd', 0, 0, 0, 8, 80, 4, 9), (5, 1, '/unknown', 'e', 0, 0, 0, 9, NULL, 5, 9), " +
                "(6, 1, '/differs', 'f', 0, 0, 0, 11, 110, 6, 9)",
            "INSERT INTO novel_chapter_number_override(novel_id, url, number, source_number) " +
                "VALUES (1, '/corrected', 8, 80)",
        )

        migrate(98).shouldBeEmpty()

        texts("SELECT raw_chapter_number FROM novel_chapters ORDER BY _id") shouldBe
            listOf(null, "-1.0", "-1.0", null, null, "110.0")
        texts("SELECT chapter_number FROM novel_chapters ORDER BY _id") shouldBe
            listOf("5.5", "-1.0", "7.0", "8.0", "9.0", "11.0")
        texts("SELECT read || bookmark || last_text_progress FROM novel_chapters WHERE _id = 1") shouldBe
            listOf("1140")
    }

    @Test
    fun `a stored manga chapter's source number is unknown`() = runTest {
        seed(
            98,
            MANGA,
            "INSERT INTO chapter(id, manga_id, remote_url, remote_name, remote_chapter_number, remote_order, " +
                "remote_memo, user_read, user_bookmark, user_last_page_read, state_date_fetch) " +
                "VALUES (1, 1, '/c', 'c', 5, 1, '{}', 1, 0, 3, 9)",
        )

        migrate(98).shouldBeEmpty()

        texts("SELECT remote_supplied_number FROM chapter") shouldBe listOf(null)
        texts("SELECT remote_chapter_number || user_read || user_last_page_read FROM chapter") shouldBe listOf("5.013")
    }

    @ParameterizedTest
    @CsvSource("manga_track, tracker_id, manga_id, id", "novel_tracks, sync_id, novel_id, _id")
    fun `a tracker entry keeps its dates and everything else when the old columns go`(
        table: String,
        tracker: String,
        entry: String,
        id: String,
    ) = runTest {
        seed(
            99,
            if (table == "manga_track") MANGA else NOVEL,
            "INSERT INTO $table($id, $entry, $tracker, remote_id, library_id, title, last_chapter_read, " +
                "total_chapters, status, score, remote_url, start_date, finish_date, private, started_on, " +
                "finished_on) VALUES (4, 1, 3, 22, 33, 't', 7.5, 90, 2, 8.5, 'u', 1000, 2000, 1, '2026-07-14', NULL)",
        )
        val columns = "$id, $entry, $tracker, remote_id, library_id, title, last_chapter_read, total_chapters, " +
            "status, score, remote_url, private, started_on, quote(finished_on)"
        val row = "SELECT ${columns.split(", ").joinToString(" || '|' || ")} FROM $table"
        val before = texts(row)

        migrate(99).shouldBeEmpty()

        texts(row) shouldBe before
        texts("SELECT name FROM pragma_table_info('$table') WHERE name LIKE '%_date'").shouldBeEmpty()
    }

    /** One migration alone, in one transaction, as the production driver runs it. Returns broken foreign keys. */
    private suspend fun migrate(before: Long): List<String?> =
        DatabaseBindings.providesDatabase(driver).transactionWithResult {
            Database.Schema.migrate(driver, before, before + 1).await()
            texts("SELECT rowid FROM pragma_foreign_key_check")
        }

    private suspend fun texts(sql: String): List<String?> = driver.executeQuery(
        null,
        sql,
        { cursor -> QueryResult.Value(buildList { while (cursor.next().value) add(cursor.getString(0)) }) },
        0,
    ).await()

    private companion object {
        const val NOVEL = "INSERT INTO novels(_id, source, url, title, status, initialized, chapter_flags, " +
            "favorite_at) VALUES (1, 's', '/n/1', 'n1', 0, 1, 0, 1000)"
        const val MANGA = "INSERT INTO manga(id, source_id, remote_url, remote_title, remote_status, " +
            "state_initialized, user_reader_flags, user_chapter_flags, user_favorite_at, remote_update_strategy, " +
            "state_chapter_fetch_interval, user_notes, remote_memo) VALUES " +
            "(1, 1, 'u', 't', 0, 0, 0, 0, 0, 0, 0, '', '{}')"
    }
}
