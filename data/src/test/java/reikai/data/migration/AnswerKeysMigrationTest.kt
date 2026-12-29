package reikai.data.migration

import app.cash.sqldelight.async.coroutines.await
import app.cash.sqldelight.async.coroutines.awaitAsList
import app.cash.sqldelight.async.coroutines.awaitAsOne
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import reikai.data.translate.EntryTranslationSettingsRepositoryImpl
import reikai.data.translate.TranslationCacheRepositoryImpl
import reikai.domain.library.StoredType
import reikai.domain.translate.CachedChapter
import reikai.domain.translate.RenewedChapter
import tachiyomi.data.Database
import tachiyomi.data.DatabaseBindings
import java.io.File

/** Check the answer cache created by the full migration chain. */
class AnswerKeysMigrationTest {

    private lateinit var file: File
    private lateinit var driver: JdbcSqliteDriver

    @BeforeEach
    fun setUp() = runTest {
        file = File.createTempFile("answer-keys", ".db")
        File("src/main/sqldelight/43.db").copyTo(file, overwrite = true)
        driver = JdbcSqliteDriver("jdbc:sqlite:${file.absolutePath}")
        DatabaseBindings.providesDatabase(driver).transaction {
            Database.Schema.migrate(driver, 43, Database.Schema.version).await()
        }
    }

    @AfterEach
    fun tearDown() {
        driver.close()
        file.delete()
    }

    @Test
    fun `an unassigned answer stays cached when a chapter is forgotten`() = runTest {
        val database = DatabaseBindings.providesDatabase(driver)
        driver.execute(null, "INSERT INTO translation_segment_total(id, bytes) VALUES (0, 0)", 0).await()
        driver.execute(
            null,
            "INSERT INTO translation_segment(key, translation, bytes, last_used) VALUES ('old', 'A', 2, 0)",
            0,
        ).await()

        val cache = TranslationCacheRepositoryImpl(database)
        cache.forget(emptyList(), listOf(CachedChapter(StoredType.MANGA, 1, 1)))

        cache.get(listOf("old")) shouldBe mapOf("old" to "A")
        database.translationQueries.total().awaitAsOne() shouldBe 2L
        database.local_moveQueries.pendingCarries().awaitAsList() shouldBe emptyList()
    }

    @Test
    fun `refiling an answer keeps its payment time separate from unpaid answers`() = runTest {
        val database = DatabaseBindings.providesDatabase(driver)
        driver.execute(null, "INSERT INTO translation_segment_total(id, bytes) VALUES (0, 0)", 0).await()
        driver.execute(
            null,
            "INSERT INTO translation_segment(key, translation, bytes, last_used) VALUES ('old', 'A', 2, 0)",
            0,
        ).await()

        val cache = TranslationCacheRepositoryImpl(database)
        cache.putPaid(mapOf("new" to "B"), null, 10)
        // No series row 1 in the snapshot: the mark for it is ignored, as the other translation tables ignore one
        cache.renew(listOf(RenewedChapter(StoredType.MANGA, 1, "/c", "en")), 5)
        cache.put(mapOf("new" to "B"), null)

        cache.paidSince(listOf("old", "new"), 1) shouldBe mapOf("new" to "B")
        cache.renewedAt(RenewedChapter(StoredType.MANGA, 1, "/c", "en")) shouldBe null
    }

    @Test
    fun `a chapter epoch has no separate address until its chapter moves`() = runTest {
        val database = DatabaseBindings.providesDatabase(driver)
        driver.execute(
            null,
            "INSERT INTO novels(_id, source, url, title, status, initialized, chapter_flags, favorite_at) " +
                "VALUES (1, 'local', '/n', 'N', 0, 0, 0, 0)",
            0,
        ).await()
        driver.execute(
            null,
            "INSERT INTO translation_chapter(content_type, entry_id, chapter_url, epoch) VALUES (1, 1, '/c', 'e')",
            0,
        ).await()

        val settings = EntryTranslationSettingsRepositoryImpl(database).settingsOf(StoredType.NOVELS, listOf(1L))

        settings.getValue(1L).chapterEpochs shouldBe mapOf("/c" to "e")
        settings.getValue(1L).chapterKeyedAs shouldBe emptyMap()
    }
}
