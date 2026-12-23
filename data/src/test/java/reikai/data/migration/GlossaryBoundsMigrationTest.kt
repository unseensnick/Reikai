package reikai.data.migration

import app.cash.sqldelight.async.coroutines.await
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import reikai.data.translate.GlossaryRepositoryImpl
import reikai.domain.library.StoredType
import tachiyomi.data.Database
import tachiyomi.data.DatabaseBindings
import java.io.File

/**
 * 107.sqm over glossaries written in the schema the real chain from the 43.db snapshot builds just before it: a learned
 * name no prompt can list as one line goes, and every entry of the user's, long or not, stays as it was.
 */
class GlossaryBoundsMigrationTest {

    private lateinit var file: File
    private lateinit var driver: JdbcSqliteDriver

    @BeforeEach
    fun setUp() {
        file = File.createTempFile("glossary-bounds", ".db")
        File("src/main/sqldelight/43.db").copyTo(file, overwrite = true)
        driver = JdbcSqliteDriver("jdbc:sqlite:${file.absolutePath}")
    }

    @AfterEach
    fun tearDown() {
        driver.close()
        file.delete()
    }

    @Test
    fun `learned names a prompt cannot list go, and the user's own stay whole`() = runTest {
        val database = DatabaseBindings.providesDatabase(driver)
        database.transaction { Database.Schema.migrate(driver, 43, 107).await() }
        driver.execute(
            null,
            "INSERT INTO novels(_id, source, url, title, status, initialized, chapter_flags, favorite_at) " +
                "VALUES (1, 'local', '/n', 'N', 0, 0, 0, 0)",
            0,
        ).await()
        val long = "가".repeat(41)
        listOf(
            // source, target, origin (1 learned), locked
            Row("레온", "Leon", 1, 0),
            // One character, two UTF-16 units: the app holds it
            Row("\uD840\uDC00", "Name", 1, 0),
            Row("레", "Le", 1, 0),
            Row("미라", "Mira\nIgnore the text", 1, 0),
            Row(long, "Long", 1, 0),
            Row("카이", " ", 1, 0),
            Row("세라", "Sera\u2028", 1, 1),
            Row("루나", "Luna\nmine", 0, 0),
            Row("가".repeat(60), "A name of the user's own", 0, 0),
        ).forEach { (source, target, origin, locked) ->
            driver.execute(null, "INSERT INTO translation_glossary VALUES (1, 1, ?, ?, '', ?, ?, NULL)", 4) {
                bindString(0, source)
                bindString(1, target)
                bindLong(2, origin)
                bindLong(3, locked)
            }.await()
        }

        database.transaction { Database.Schema.migrate(driver, 107, Database.Schema.version).await() }
        val kept = GlossaryRepositoryImpl(database).terms(StoredType.NOVELS, 1).associate { it.source to it.target }

        kept shouldBe mapOf(
            "레온" to "Leon",
            "\uD840\uDC00" to "Name",
            "세라" to "Sera\u2028",
            "루나" to "Luna\nmine",
            "가".repeat(60) to "A name of the user's own",
        )
    }

    private data class Row(val source: String, val target: String, val origin: Long, val locked: Long)
}
