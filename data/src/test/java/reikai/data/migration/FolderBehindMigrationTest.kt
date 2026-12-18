package reikai.data.migration

import app.cash.sqldelight.async.coroutines.await
import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import tachiyomi.data.Database
import tachiyomi.data.DatabaseBindings
import java.io.File

/**
 * 100.sqm over rows written in the schema the real chain from the 43.db snapshot builds just before it, so they keep
 * their shape however many migrations follow.
 */
class FolderBehindMigrationTest {

    private lateinit var file: File
    private lateinit var driver: JdbcSqliteDriver

    @BeforeEach
    fun setUp() {
        file = File.createTempFile("folder-behind", ".db")
        File("src/main/sqldelight/43.db").copyTo(file, overwrite = true)
        driver = JdbcSqliteDriver("jdbc:sqlite:${file.absolutePath}")
    }

    @AfterEach
    fun tearDown() {
        driver.close()
        file.delete()
    }

    @Test
    fun `every series with epochs starts with its folder marked behind, one with only chapter epochs given a row`() =
        runTest {
            val database = DatabaseBindings.providesDatabase(driver)
            // Rows for series that exist, as 101.sqm drops a deleted series' rows
            database.transaction { Database.Schema.migrate(driver, 43, 62).await() }
            exec(
                "INSERT INTO manga(id, source_id, remote_url, remote_title, remote_status, remote_update_strategy, " +
                    "remote_memo, user_favorite_at, user_notes, user_reader_flags, user_chapter_flags, " +
                    "state_chapter_last_update, state_chapter_next_update, state_chapter_fetch_interval, " +
                    "state_cover_last_modified, state_initialized) VALUES " +
                    "(6, 1, '/m/6', 'm6', 0, 0, X'7B7D', 0, '', 0, 0, 0, 0, 0, 0, 1)",
            )
            exec(
                "INSERT INTO novels(_id, source, url, title, status, initialized, chapter_flags, favorite_at, " +
                    "last_update, cover_last_modified, next_update) VALUES (5, 's', '/n/5', 'n5', 0, 1, 0, 0, 0, 0, 0)",
            )
            database.transaction { Database.Schema.migrate(driver, 62, 100).await() }
            exec("INSERT INTO translation_series(content_type, entry_id, epoch) VALUES (1, 5, 'e')")
            exec("INSERT INTO translation_chapter(content_type, entry_id, chapter_url, epoch) VALUES (0, 6, '/c', 'c')")

            database.transaction { Database.Schema.migrate(driver, 100, Database.Schema.version).await() }

            rows() shouldBe listOf(Triple(0L, 6L, 1L), Triple(1L, 5L, 1L))
        }

    private suspend fun exec(sql: String) {
        driver.execute(null, sql, 0).await()
    }

    private suspend fun rows(): List<Triple<Long, Long, Long>> = driver.executeQuery(
        null,
        "SELECT content_type, entry_id, folder_behind FROM translation_series ORDER BY content_type, entry_id",
        { cursor ->
            QueryResult.Value(
                buildList {
                    while (cursor.next().value) {
                        add(
                            Triple(cursor.getLong(0)!!, cursor.getLong(1)!!, cursor.getLong(2)!!),
                        )
                    }
                },
            )
        },
        0,
    ).await()
}
