package reikai.data.translate

import app.cash.sqldelight.async.coroutines.awaitAsOne
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import reikai.domain.library.StoredType
import reikai.domain.translate.GlossaryTerm
import reikai.domain.translate.NovelTranslationSettingsRepository
import tachiyomi.data.Database
import tachiyomi.data.DatabaseBindings

class TranslationRepositoriesTest {

    private val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
    private lateinit var database: Database

    @BeforeEach
    fun setUp() = runTest {
        Database.Schema.create(driver).await()
        driver.execute(null, "PRAGMA foreign_keys=ON", 0).await()
        driver.execute(
            null,
            "INSERT INTO novels(_id, source, url, title, status, initialized, chapter_flags, favorite_at) " +
                "VALUES (1, 'src', '/novel', 'Title', 0, 0, 0, 0)",
            0,
        ).await()
        driver.execute(
            null,
            "INSERT INTO manga(id, source_id, remote_url, remote_title, remote_status, state_initialized, " +
                "user_reader_flags, user_chapter_flags, state_cover_last_modified, user_favorite_at, " +
                "remote_update_strategy, state_chapter_fetch_interval, user_notes, remote_memo) " +
                "VALUES (1, 7, '/manga', 'Title', 0, 0, 0, 0, 0, 0, 0, 0, '', '{}')",
            0,
        ).await()
        database = DatabaseBindings.providesDatabase(driver)
    }

    @AfterEach
    fun tearDown() {
        driver.close()
    }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `a glossary keeps the user's entry over a learned name and forgets a deleted one`(type: StoredType) = runTest {
        val glossary = GlossaryRepositoryImpl(database)
        glossary.put(type, 1, GlossaryTerm("레온", "Leon", "character"))
        glossary.put(type, 1, GlossaryTerm("성", "Castle", locked = true, learned = true))

        glossary.learn(type, 1, listOf(GlossaryTerm("레온", "Reon"), GlossaryTerm("미라", "Mira", "character")))
        glossary.delete(type, 1, "성")

        glossary.terms(type, 1).sortedBy { it.source } shouldBe listOf(
            GlossaryTerm("레온", "Leon", "character"),
            GlossaryTerm("미라", "Mira", "character", learned = true),
        )
    }

    @Test
    fun `the user's own glossary edits announce the entry, a learned name does not`() = runTest {
        val glossary = GlossaryRepositoryImpl(database)
        val announced = mutableListOf<Pair<StoredType, Long>>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            glossary.userTermsChanged.collect { announced += it }
        }

        glossary.put(StoredType.NOVELS, 1, GlossaryTerm("레온", "Leon"))
        glossary.learn(StoredType.NOVELS, 1, listOf(GlossaryTerm("미라", "Mira")))
        glossary.delete(StoredType.NOVELS, 1, "레온")

        announced shouldBe listOf(StoredType.NOVELS to 1L, StoredType.NOVELS to 1L)
    }

    @Test
    fun `a novel's epoch is the same on a fresh install until Retranslate replaces it`() = runTest {
        val settings = NovelTranslationSettingsRepositoryImpl(database)
        val first = settings.epoch(1)

        val renewed = settings.renewEpoch(1)

        (first to settings.epoch(1)) shouldBe (NovelTranslationSettingsRepository.FIRST_EPOCH to renewed)
        renewed shouldNotBe first
    }

    @Test
    fun `stored units are found by key and kept counted`() = runTest {
        val cache = TranslationCacheRepositoryImpl(database)

        cache.put(mapOf("a" to "A", "b" to "BB"))
        cache.put(mapOf("a" to "AAA"))

        cache.get(listOf("a", "b", "c")) shouldBe mapOf("a" to "AAA", "b" to "BB")
        database.translationQueries.total().awaitAsOne() shouldBe ("a".length + 3 + "b".length + 2).toLong()
    }

    @Test
    fun `the cache evicts the least recently used past its cap`() = runTest {
        val cache = TranslationCacheRepositoryImpl(database)
        val megabyte = "x".repeat(1024 * 1024)

        (0 until 66).forEach { cache.put(mapOf("k$it" to megabyte)) }

        cache.get(listOf("k0")) shouldBe emptyMap()
        cache.get(listOf("k65")) shouldNotBe emptyMap<String, String>()
    }
}
