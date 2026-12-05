package reikai.novel.translate

import io.kotest.matchers.shouldBe
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import reikai.domain.source.SourceKey
import reikai.domain.translate.TranslationCacheRepository
import reikai.domain.translate.TranslationPreferences
import reikai.novel.translate.engine.EngineSelection
import reikai.novel.translate.engine.Readiness
import reikai.novel.translate.engine.TagHandling
import reikai.novel.translate.engine.TranslationEngine
import reikai.novel.translate.engine.TranslationRequest
import reikai.novel.translate.engine.TranslationResult
import reikai.presentation.recents.EmittingPreferenceStore
import reikai.presentation.translate.BrowseTitlesModel
import reikai.util.resetVirtualDispatchers
import reikai.util.virtualDispatchers

/** Titles in browse and on a details page, translated for display in batches, manga and novels alike. */
class TitleTranslatorTest {

    private class Engine(override val isOffline: Boolean = false) : TranslationEngine {
        override val id = 9L
        override val name = "Engine"
        override val requiresApiKey = false
        override val isRateLimited = false
        override val tags = TagHandling.AS_WRITTEN
        val requests = mutableListOf<List<String>>()
        var readiness = Readiness.READY
        var fail = false
        var gate: kotlinx.coroutines.CompletableDeferred<Unit>? = null

        override suspend fun readiness(from: String, to: String) = readiness

        override suspend fun translate(request: TranslationRequest): TranslationResult {
            requests += request.texts
            gate?.await()
            if (fail) return TranslationResult.Error("down")
            return TranslationResult.Success(request.texts.map { "${request.to.uppercase()} $it" })
        }
    }

    private class Cache : TranslationCacheRepository {
        val rows = mutableMapOf<String, String>()
        override suspend fun get(keys: Collection<String>) = rows.filterKeys { it in keys }
        override suspend fun put(entries: Map<String, String>) = rows.putAll(entries)
        override suspend fun clear() = rows.clear()
    }

    private var engine = Engine()
    private val preferences = TranslationPreferences(EmittingPreferenceStore()).apply {
        translateTitles().set(true)
        targetLanguage().set("en")
    }
    private val cache = Cache()
    private val modelsReady = MutableSharedFlow<Unit>()
    private val translator get() = TitleTranslator(
        preferences,
        object : EngineSelection {
            override fun selected() = engine
        },
        TranslationStorage(cache, mockk()),
        mockk(),
        mockk(),
    )

    @BeforeEach
    fun setUp() {
        virtualDispatchers()
    }

    @AfterEach
    fun tearDown() = resetVirtualDispatchers()

    @Test
    fun `titles are sent once in one batch, then read from the cache`() = runTest {
        val first = translator.translate(listOf("가", "나"), "ko")
        val second = translator.translate(listOf("나", "가"), "ko")

        (engine.requests to second) shouldBe (listOf(listOf("가", "나")) to first)
    }

    @ParameterizedTest(name = "{0} from {1}")
    @CsvSource("network, en", "device, auto")
    fun `titles already in the target language, or of no language on the device, are left alone`(
        kind: String,
        from: String,
    ) = runTest {
        engine = Engine(isOffline = kind == "device")

        (translator.translate(listOf("가"), from) to engine.requests) shouldBe
            (emptyMap<String, String>() to emptyList<List<String>>())
    }

    @Test
    fun `a title shown while its language model downloaded is asked again once it lands`() = runTest {
        val model = BrowseTitlesModel(SourceKey.Novel("ko-source"), translatorFor("ko"))
        engine.readiness = Readiness.DOWNLOADING
        model.shown("a", "가")
        advanceUntilIdle()

        engine.readiness = Readiness.READY
        modelsReady.emit(Unit)
        advanceUntilIdle()

        model.titles.value["a"] shouldBe "EN 가"
    }

    @Test
    fun `a new target language asks for every title again in it`() = runTest {
        val model = BrowseTitlesModel(SourceKey.Novel("ko-source"), translatorFor("ko"))
        model.shown("a", "가")
        advanceUntilIdle()

        preferences.targetLanguage().set("de")
        advanceUntilIdle()

        model.titles.value["a"] shouldBe "DE 가"
    }

    @Test
    fun `a row failed twice is not asked for again with later rows`() = runTest {
        val model = BrowseTitlesModel(SourceKey.Novel("ko-source"), translatorFor("ko"))
        engine.fail = true
        listOf("a" to "가", "b" to "나").forEach { (key, title) ->
            model.shown(key, title)
            advanceUntilIdle()
        }
        engine.requests.clear()

        model.shown("c", "다")
        advanceUntilIdle()

        engine.requests shouldBe listOf(listOf("나", "다"))
    }

    @Test
    fun `an answer for a title a row no longer shows is not put on that row`() = runTest {
        val model = BrowseTitlesModel(SourceKey.Novel("ko-source"), translatorFor("ko"))
        engine.gate = kotlinx.coroutines.CompletableDeferred()
        model.shown("a", "가")
        advanceTimeBy(1_000)

        model.shown("a", "나")
        engine.gate!!.complete(Unit)
        advanceUntilIdle()

        model.titles.value["a"] shouldBe "EN 나"
    }

    @Test
    fun `a row whose title changes on screen is asked for the new one`() = runTest {
        val model = BrowseTitlesModel(SourceKey.Novel("ko-source"), translatorFor("ko"))
        model.shown("a", "가")
        advanceUntilIdle()

        model.shown("a", "나")
        advanceUntilIdle()

        model.titles.value["a"] shouldBe "EN 나"
    }

    @Test
    fun `a row whose batch failed is asked again with the next`() = runTest {
        val model = BrowseTitlesModel(SourceKey.Novel("ko-source"), translatorFor("ko"))
        engine.fail = true
        model.shown("a", "가")
        advanceUntilIdle()

        engine.fail = false
        model.shown("b", "나")
        advanceUntilIdle()

        model.titles.value shouldBe mapOf("a" to "EN 가", "b" to "EN 나")
    }

    @Test
    fun `a batch asks for sixty rows at most, the latest shown`() = runTest {
        val model = BrowseTitlesModel(SourceKey.Novel("ko-source"), translatorFor("ko"))
        engine.fail = true
        (1..70).forEach { model.shown("$it", "가$it") }
        advanceUntilIdle()
        engine.requests.clear()

        engine.fail = false
        model.shown("71", "가71")
        advanceUntilIdle()

        engine.requests.single().let { it.size to it.last() } shouldBe (60 to "가71")
    }

    @Test
    fun `a batch out as the target language changes leaves no title in the language before`() = runTest {
        val model = BrowseTitlesModel(SourceKey.Novel("ko-source"), translatorFor("ko"))
        engine.gate = kotlinx.coroutines.CompletableDeferred()
        model.shown("a", "가")
        advanceTimeBy(1_000)

        preferences.targetLanguage().set("de")
        engine.gate!!.complete(Unit)
        advanceUntilIdle()

        model.titles.value shouldBe mapOf("a" to "DE 가")
    }

    @Test
    fun `a page of rows coming on screen together costs one request, later ones the next`() = runTest {
        val model = BrowseTitlesModel(SourceKey.Novel("ko-source"), translatorFor("ko"))

        listOf("a" to "가", "b" to "나", "c" to "다").forEach { (key, title) -> model.shown(key, title) }
        advanceUntilIdle()
        model.shown("d", "라")
        advanceUntilIdle()

        (engine.requests to model.titles.value["d"]) shouldBe
            (listOf(listOf("가", "나", "다"), listOf("라")) to "EN 라")
    }

    // A translator whose sources all write in [language], without a source manager to ask
    private fun translatorFor(language: String) = TitleTranslator(
        preferences,
        object : EngineSelection {
            override fun selected() = engine
            override val modelsReady = this@TitleTranslatorTest.modelsReady
        },
        TranslationStorage(cache, mockk()),
        mockk(),
        mockk { io.mockk.coEvery { langOf(any()) } returns language },
    )
}
