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
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.EnumSource
import reikai.domain.library.StoredType
import reikai.domain.translate.GlossaryTerm
import reikai.domain.translate.NovelTranslationSettings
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
    fun `a novel has no epoch of its own on a fresh install until Retranslate makes one`() = runTest {
        val settings = NovelTranslationSettingsRepositoryImpl(database)
        val first = settings.settingsOf(listOf(1L))[1L]?.epoch

        val renewed = settings.renewEpoch(1)

        first shouldBe null
        settings.settingsOf(listOf(1L)).getValue(1L).epoch shouldBe renewed
    }

    @Test
    fun `a chapter has no epoch of its own until forgotten, then a new one each time`() = runTest {
        val settings = NovelTranslationSettingsRepositoryImpl(database)
        suspend fun epochs() = settings.settingsOf(listOf(1L))[1L]?.chapterEpochs.orEmpty()
        val before = epochs()

        settings.renewChapterEpochs(1, listOf("/c"))
        val first = epochs()["/c"]
        settings.renewChapterEpochs(1, listOf("/c"))
        val second = epochs()["/c"]

        before shouldBe emptyMap()
        first shouldNotBe null
        second shouldNotBe first
    }

    @Test
    fun `a restore fills the chapter epochs the device has not set`() = runTest {
        val settings = NovelTranslationSettingsRepositoryImpl(database)
        settings.renewChapterEpochs(1, listOf("/a"))
        val mine = settings.settingsOf(listOf(1L)).getValue(1L).chapterEpochs.getValue("/a")

        settings.restore(1, NovelTranslationSettings(chapterEpochs = mapOf("/a" to "theirs", "/b" to "theirs")))

        settings.settingsOf(listOf(1L)).getValue(1L).chapterEpochs shouldBe mapOf("/a" to mine, "/b" to "theirs")
    }

    @ParameterizedTest(name = "on the device {0}: {1}")
    @CsvSource("ko, ko", ", ja")
    fun `a restore fills the source language the device has not set`(mine: String?, kept: String) = runTest {
        val settings = NovelTranslationSettingsRepositoryImpl(database)
        mine?.let { settings.setSourceLanguage(1, it) }

        settings.restore(1, NovelTranslationSettings(sourceLanguage = "ja"))

        settings.settingsOf(listOf(1L)).getValue(1L).sourceLanguage shouldBe kept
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
