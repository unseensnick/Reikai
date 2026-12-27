package reikai.data.migration

import app.cash.sqldelight.async.coroutines.await
import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import tachiyomi.data.Database
import tachiyomi.data.DatabaseBindings
import java.io.File

/**
 * 85.sqm and 110.sqm over novel groups and a manga group, all stitched, reached from the committed 43.db
 * snapshot through the real migrations (database.md). Only the novel stitch rules changed in each.
 */
class NovelRestitchMigrationTest {

    private lateinit var file: File
    private lateinit var driver: JdbcSqliteDriver

    /** The seeded library in the schema [before] migrates from. */
    private suspend fun seed(before: Long) {
        file = File.createTempFile("novel-restitch", ".db")
        File("src/main/sqldelight/43.db").copyTo(file, overwrite = true)
        driver = JdbcSqliteDriver("jdbc:sqlite:${file.absolutePath}")
        DatabaseBindings.providesDatabase(driver).transaction {
            Database.Schema.migrate(driver, 43, before).await()
        }
        SEED.forEach { driver.execute(null, it, 0).await() }
    }

    @AfterEach
    fun tearDown() {
        driver.close()
        file.delete()
    }

    @ParameterizedTest
    @ValueSource(longs = [85, 110])
    fun `every novel group restitches once and a manga group keeps its stitch`(before: Long) = runTest {
        seed(before)

        val foreignKeyFailures = migrate(before)

        longs("SELECT group_id FROM merged_group_ranking") shouldBe listOf(2L)
        // Once each: 3 was listed already, and 4 was being restitched when the app closed.
        longs("SELECT group_id FROM merged_group_pending WHERE claimed = 0 ORDER BY group_id") shouldBe
            listOf(1L, 3L, 4L)
        foreignKeyFailures.shouldBeEmpty()
    }

    @Test
    fun `chapters, marks, corrections and the stored lists are left as they were`() = runTest {
        seed(110)
        val before = otherRows()

        val _ = migrate(110)

        before.keys shouldContainAll
            listOf("novel_chapters", "novel_chapter_copy_mark", "novel_chapter_number_override", "merge_group_novel")
        otherRows() shouldBe before
    }

    /** One migration alone, in one transaction, as the production driver runs it. Returns what the foreign-key check
     *  reports. */
    private suspend fun migrate(before: Long): List<Long> =
        DatabaseBindings.providesDatabase(driver).transactionWithResult {
            Database.Schema.migrate(driver, before, before + 1).await()
            longs("SELECT rowid FROM pragma_foreign_key_check")
        }

    /** Every row of every filled table but the two the restitch is asked for through. */
    private suspend fun otherRows(): Map<String, List<String>> =
        strings("SELECT name FROM sqlite_master WHERE type = 'table'")
            .filterNot { it == "merged_group_ranking" || it == "merged_group_pending" }
            .associateWith { table ->
                val row = strings("SELECT 'quote(\"' || name || '\")' FROM pragma_table_info('$table')")
                strings("SELECT ${row.joinToString(" || ',' || ")} FROM \"$table\"")
            }
            .filterValues { it.isNotEmpty() }

    private suspend fun strings(sql: String): List<String> = driver.executeQuery(
        null,
        sql,
        { cursor -> QueryResult.Value(buildList { while (cursor.next().value) add(cursor.getString(0)!!) }) },
        0,
    ).await()

    private suspend fun longs(sql: String): List<Long> = driver.executeQuery(
        null,
        sql,
        { cursor -> QueryResult.Value(buildList { while (cursor.next().value) add(cursor.getLong(0)!!) }) },
        0,
    ).await()

    companion object {
        private val SEED = listOf(
            "INSERT INTO novels(_id, source, url, title, status, initialized, chapter_flags, favorite_at) " +
                "VALUES (1, 's', '/n/1', 'n1', 0, 1, 0, 1000), (2, 't', '/n/2', 'n1', 0, 1, 0, 1000), " +
                "(3, 's', '/n/3', 'n3', 0, 1, 0, 1000), (4, 's', '/n/4', 'n4', 0, 1, 0, 1000)",
            "INSERT INTO novel_chapters(_id, novel_id, url, name, read, bookmark, last_text_progress, " +
                "chapter_number, source_order, date_fetch) VALUES " +
                "(1, 1, '/c/1', 'Chapter 2: Quiet Harbour', 0, 1, 40, 2, 1, 0), " +
                "(2, 2, '/c/2', 'Chapter 2: Quite Harbour', 1, 0, 100, 2, 1, 0)",
            "INSERT INTO novel_chapter_copy_mark(novel_id, url, copy_group) VALUES (1, '/c/1', 7), (2, '/c/2', -1)",
            "INSERT INTO novel_chapter_number_override(novel_id, url, number, source_number) VALUES (2, '/c/2', 2, 12)",
            "INSERT INTO merge_group(_id, content_type) VALUES (1, 1), (2, 0), (3, 1), (4, 1)",
            "INSERT INTO merge_group_novel(group_id, novel_id) VALUES (1, 1), (1, 2), (3, 3), (4, 4)",
            "INSERT INTO merged_novel_chapter_unit(chapter_id, group_id, unit, copy_order, derived_name, " +
                "derived_number) VALUES (1, 1, 0, 0, 'Chapter 2: Quiet Harbour', 2), " +
                "(2, 1, 1, 0, 'Chapter 2: Quite Harbour', 2)",
            "INSERT INTO merged_group_ranking(group_id, ranking) VALUES (1, 'r'), (2, 'r'), (3, 'r'), (4, 'r')",
            // The membership triggers list the group as it is seeded; a reconcile would have cleared that.
            "DELETE FROM merged_group_pending WHERE claimed = 0",
            "INSERT INTO merged_group_pending(group_id, claimed) VALUES (3, 0), (4, 1)",
        )
    }
}
