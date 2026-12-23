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

/**
 * 103.sqm to 105.sqm over a cache written in the schema the real chain from the 43.db snapshot builds just before them:
 * every answer stored then survives, named for no chapter, and is still found and counted.
 */
class AnswerKeysMigrationTest {

    private lateinit var file: File
    private lateinit var driver: JdbcSqliteDriver

    @BeforeEach
    fun setUp() {
        file = File.createTempFile("answer-keys", ".db")
        File("src/main/sqldelight/43.db").copyTo(file, overwrite = true)
        driver = JdbcSqliteDriver("jdbc:sqlite:${file.absolutePath}")
    }

    @AfterEach
    fun tearDown() {
        driver.close()
        file.delete()
    }

    @Test
    fun `an answer cached before survives unnamed, found by its key and gone with no chapter's forget`() = runTest {
        val database = DatabaseBindings.providesDatabase(driver)
        database.transaction { Database.Schema.migrate(driver, 43, 103).await() }
        driver.execute(null, "INSERT INTO translation_segment_total(id, bytes) VALUES (0, 0)", 0).await()
        driver.execute(
            null,
            "INSERT INTO translation_segment(key, translation, bytes, last_used) VALUES ('old', 'A', 2, 0)",
            0,
        ).await()

        database.transaction { Database.Schema.migrate(driver, 103, Database.Schema.version).await() }
        val cache = TranslationCacheRepositoryImpl(database)
        cache.forget(emptyList(), listOf(CachedChapter(StoredType.MANGA, 1, 1)))

        cache.get(listOf("old")) shouldBe mapOf("old" to "A")
        database.translationQueries.total().awaitAsOne() shouldBe 2L
        database.local_moveQueries.pendingCarries().awaitAsList() shouldBe emptyList()
    }

    // 108.sqm: an answer cached before has no time it was paid for, so a chapter given Translate again after the upgrade
    // asks it anew, and one paid for after the mark counts; a refiling keeps the row's time
    @Test
    fun `an answer cached before 108 counts as paid for before any Translate again`() = runTest {
        val database = DatabaseBindings.providesDatabase(driver)
        database.transaction { Database.Schema.migrate(driver, 43, 103).await() }
        driver.execute(null, "INSERT INTO translation_segment_total(id, bytes) VALUES (0, 0)", 0).await()
        driver.execute(
            null,
            "INSERT INTO translation_segment(key, translation, bytes, last_used) VALUES ('old', 'A', 2, 0)",
            0,
        ).await()

        database.transaction { Database.Schema.migrate(driver, 103, Database.Schema.version).await() }
        val cache = TranslationCacheRepositoryImpl(database)
        cache.putPaid(mapOf("new" to "B"), null, 10)
        // No series row 1 in the snapshot: the mark for it is ignored, as the other translation tables ignore one
        cache.renew(listOf(RenewedChapter(StoredType.MANGA, 1, "/c", "en")), 5)
        cache.put(mapOf("new" to "B"), null)

        cache.paidSince(listOf("old", "new"), 1) shouldBe mapOf("new" to "B")
        cache.renewedAt(RenewedChapter(StoredType.MANGA, 1, "/c", "en")) shouldBe null
    }

    // 106.sqm adds where a moved chapter was keyed beside its epoch: a chapter epoch written before keeps its value and
    // names no keyed address, so its old answers are still looked up under its own series
    @Test
    fun `a chapter epoch written before keeps its value and no keyed address`() = runTest {
        val database = DatabaseBindings.providesDatabase(driver)
        database.transaction { Database.Schema.migrate(driver, 43, 106).await() }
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

        database.transaction { Database.Schema.migrate(driver, 106, Database.Schema.version).await() }
        val settings = EntryTranslationSettingsRepositoryImpl(database).settingsOf(StoredType.NOVELS, listOf(1L))

        settings.getValue(1L).chapterEpochs shouldBe mapOf("/c" to "e")
        settings.getValue(1L).chapterKeyedAs shouldBe emptyMap()
    }
}
