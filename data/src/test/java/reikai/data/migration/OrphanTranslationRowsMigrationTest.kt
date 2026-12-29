package reikai.data.migration

import app.cash.sqldelight.async.coroutines.await
import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import tachiyomi.data.Database
import tachiyomi.data.DatabaseBindings
import java.io.File

/** The migrated triggers must distinguish a manga and a novel with the same row id. */
class OrphanTranslationRowsMigrationTest {

    private lateinit var file: File
    private lateinit var driver: JdbcSqliteDriver

    @BeforeEach
    fun setUp() {
        file = File.createTempFile("orphan-translation", ".db")
        File("src/main/sqldelight/43.db").copyTo(file, overwrite = true)
        driver = JdbcSqliteDriver("jdbc:sqlite:${file.absolutePath}")
    }

    @AfterEach
    fun tearDown() {
        driver.close()
        file.delete()
    }

    // Each table with a row written as the app writes it: {t} the content type, {id} the series, {v} what is written
    @ParameterizedTest(name = "{0}")
    @CsvSource(
        delimiter = '|',
        value = [
            "translation_series|INSERT INTO translation_series(content_type, entry_id, epoch) " +
                "VALUES ({t}, {id}, '{v}') " +
                "ON CONFLICT(content_type, entry_id) DO UPDATE SET epoch = excluded.epoch|epoch",
            "translation_glossary|INSERT OR IGNORE INTO translation_glossary(content_type, entry_id, source, " +
                "target, kind, origin, locked) VALUES ({t}, {id}, '{v}', 'x', 'name', 0, 0)|source",
            "translation_chapter|INSERT OR REPLACE INTO translation_chapter(content_type, entry_id, " +
                "chapter_url, epoch) VALUES ({t}, {id}, '{v}', 'e')|chapter_url",
            "translation_fix|INSERT OR REPLACE INTO translation_fix(content_type, entry_id, scope, key, fix) " +
                "VALUES ({t}, {id}, 0, '{v}', 1)|key",
        ],
    )
    fun `only a surviving series keeps its rows and accepts late writes after an upgrade`(
        table: String,
        write: String,
        column: String,
    ) = runTest {
        val database = DatabaseBindings.providesDatabase(driver)
        database.transaction { Database.Schema.migrate(driver, 43, PARENTS_SHAPE).await() }
        PARENTS.forEach { exec(it) }
        database.transaction { Database.Schema.migrate(driver, PARENTS_SHAPE, Database.Schema.version).await() }
        val written = { type: Int, id: Int, value: String ->
            write.replace("{t}", "$type").replace("{id}", "$id").replace("{v}", value)
        }
        exec(written(0, 1, "before"))
        exec(written(1, 1, "before"))

        exec("DELETE FROM manga WHERE id = 1")
        ids("SELECT content_type, entry_id FROM $table") shouldBe listOf(1L to 1L)
        exec(written(0, 1, "after"))
        exec(written(1, 1, "after"))
        ids("SELECT content_type, entry_id FROM $table WHERE $column = 'after'") shouldBe listOf(1L to 1L)

        exec("DELETE FROM novels WHERE _id = 1")
        exec(written(1, 1, "late"))
        ids("SELECT content_type, entry_id FROM $table").shouldBeEmpty()
        ids("SELECT 0, 0 FROM pragma_foreign_key_check").shouldBeEmpty()
    }

    private suspend fun exec(sql: String) {
        driver.execute(null, sql, 0).await()
    }

    private suspend fun ids(query: String): List<Pair<Long, Long>> = driver.executeQuery(
        null,
        query,
        { cursor ->
            QueryResult.Value(buildList { while (cursor.next().value) add(cursor.getLong(0)!! to cursor.getLong(1)!!) })
        },
        0,
    ).await()

    private companion object {
        // The schema these inserts are written in, as InstantDatesMigrationTest seeds it
        const val PARENTS_SHAPE = 62L

        val PARENTS = listOf(
            "INSERT INTO manga(id, source_id, remote_url, remote_title, remote_status, remote_update_strategy, " +
                "remote_memo, user_favorite_at, user_notes, user_reader_flags, user_chapter_flags, " +
                "state_chapter_last_update, state_chapter_next_update, state_chapter_fetch_interval, " +
                "state_cover_last_modified, state_initialized) VALUES " +
                "(1, 1, '/m/1', 'm1', 0, 0, X'7B7D', 0, '', 0, 0, 0, 0, 0, 0, 1)",
            "INSERT INTO novels(_id, source, url, title, status, initialized, chapter_flags, favorite_at, " +
                "last_update, cover_last_modified, next_update) VALUES (1, 's', '/n/1', 'n1', 0, 1, 0, 0, 0, 0, 0)",
        )
    }
}
