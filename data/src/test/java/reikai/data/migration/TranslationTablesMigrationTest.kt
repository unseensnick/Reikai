package reikai.data.migration

import app.cash.sqldelight.async.coroutines.await
import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import tachiyomi.data.Database
import tachiyomi.data.DatabaseBindings
import java.io.File

/**
 * 99.sqm over a manga and a novel of the same row id, each with a row in every per-type translation table, reached
 * from the committed 43.db snapshot through the real migrations (database.md).
 */
class TranslationTablesMigrationTest {

    private lateinit var file: File
    private lateinit var driver: JdbcSqliteDriver

    @BeforeEach
    fun setUp() = runTest {
        file = File.createTempFile("translation-tables", ".db")
        File("src/main/sqldelight/43.db").copyTo(file, overwrite = true)
        driver = JdbcSqliteDriver("jdbc:sqlite:${file.absolutePath}")
        DatabaseBindings.providesDatabase(driver).transaction {
            Database.Schema.migrate(driver, 43, BEFORE).await()
        }
        SEED.forEach { driver.execute(null, it, 0).await() }
    }

    @AfterEach
    fun tearDown() {
        driver.close()
        file.delete()
    }

    @Test
    fun `every per-type translation row moves to the neutral tables under its content type`() = runTest {
        val foreignKeyFailures = migrate()

        rows("SELECT * FROM translation_glossary ORDER BY content_type", columns = 8) shouldBe
            listOf("0|1|레온|Leon|character|0|1|2", "1|1|미라|Mira||1|0|null")
        rows("SELECT * FROM translation_series ORDER BY content_type", columns = 8) shouldBe
            listOf("0|1|mp|1|me|ja|0|null", "1|1|np|0|ne|ko|1|null")
        rows("SELECT * FROM translation_chapter ORDER BY content_type", columns = 4) shouldBe
            listOf("0|1|/mc|mce", "1|1|/nc|nce")
        rows("SELECT * FROM translation_fix ORDER BY content_type", columns = 5) shouldBe
            listOf("0|1|0|group|1", "1|1|1|/nc|0")
        foreignKeyFailures.shouldBeEmpty()
    }

    @Test
    fun `the per-type tables are gone`() = runTest {
        migrate()

        rows("SELECT name FROM sqlite_master WHERE name LIKE 'manga_translation%' OR name LIKE 'novel_%translation%'")
            .shouldBeEmpty()
    }

    @ParameterizedTest(name = "{0} leaves only content type {1}")
    @CsvSource("manga WHERE id = 1, 1", "novels WHERE _id = 1, 0")
    fun `a series deleted after the move takes its rows from every table, leaving the other type's`(
        series: String,
        left: String,
    ) = runTest {
        migrate()

        driver.execute(null, "DELETE FROM $series", 0).await()

        rows(
            "SELECT 'glossary', content_type FROM translation_glossary UNION ALL " +
                "SELECT 'series', content_type FROM translation_series UNION ALL " +
                "SELECT 'chapter', content_type FROM translation_chapter UNION ALL " +
                "SELECT 'fix', content_type FROM translation_fix",
            columns = 2,
        ) shouldBe listOf("glossary|$left", "series|$left", "chapter|$left", "fix|$left")
    }

    /** One transaction, as the production driver migrates. Returns what the foreign-key check reports. */
    private suspend fun migrate(): List<String> = DatabaseBindings.providesDatabase(driver).transactionWithResult {
        Database.Schema.migrate(driver, BEFORE, Database.Schema.version).await()
        rows("SELECT rowid FROM pragma_foreign_key_check")
    }

    // Each row's first [columns] joined by |, in the order the query gives
    private suspend fun rows(sql: String, columns: Int = 1): List<String> = driver.executeQuery(
        null,
        sql,
        { cursor ->
            QueryResult.Value(
                buildList {
                    while (cursor.next().value) {
                        add(
                            (0 until columns).joinToString("|") {
                                cursor.getString(it) ?: "null"
                            },
                        )
                    }
                },
            )
        },
        0,
    ).await()

    companion object {
        /** The schema version 99.sqm migrates from. */
        private const val BEFORE = 99L

        private val SEED = listOf(
            "INSERT INTO manga(id, source_id, remote_url, remote_title, remote_status, state_initialized, " +
                "user_reader_flags, user_chapter_flags, state_cover_last_modified, user_favorite_at, " +
                "remote_update_strategy, state_chapter_fetch_interval, user_notes, remote_memo) " +
                "VALUES (1, 7, '/manga', 'Title', 0, 0, 0, 0, 0, 0, 0, 0, '', '{}')",
            "INSERT INTO novels(_id, source, url, title, status, initialized, chapter_flags, favorite_at) " +
                "VALUES (1, 'src', '/novel', 'Title', 0, 0, 0, 0)",
            "INSERT INTO manga_translation_glossary VALUES (1, '레온', 'Leon', 'character', 0, 1, 2)",
            "INSERT INTO novel_translation_glossary VALUES (1, '미라', 'Mira', '', 1, 0, NULL)",
            "INSERT INTO manga_translation_settings VALUES (1, 'mp', 1, 'me', 'ja', 0)",
            "INSERT INTO novel_translation_settings(novel_id, prompt_id, learn_names, epoch, source_language, " +
                "fix_english) VALUES (1, 'np', 0, 'ne', 'ko', 1)",
            "INSERT INTO manga_chapter_translation VALUES (1, '/mc', 'mce')",
            "INSERT INTO novel_chapter_translation VALUES (1, '/nc', 'nce')",
            "INSERT INTO manga_translation_fix VALUES (1, 0, 'group', 1)",
            "INSERT INTO novel_translation_fix VALUES (1, 1, '/nc', 0)",
        )
    }
}
