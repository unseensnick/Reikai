@file:OptIn(EngineTransport::class)

package reikai.translate

import eu.kanade.tachiyomi.util.lang.Hash
import io.kotest.matchers.shouldBe
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import reikai.domain.db.PassThroughTransactions
import reikai.domain.entry.EntryId
import reikai.domain.library.StoredType
import reikai.domain.novel.local.LocalNovelLanguageRepository
import reikai.domain.novel.model.Novel
import reikai.domain.source.SourceKey
import reikai.domain.translate.CachedChapter
import reikai.domain.translate.FakeEntryTranslationSettings
import reikai.domain.translate.FakeEpochFiles
import reikai.domain.translate.FakeGlossaryRepository
import reikai.domain.translate.NoPendingCarries
import reikai.domain.translate.TranslationCacheRepository
import reikai.domain.translate.TranslationPreferences
import reikai.novel.local.LocalNovelSource
import reikai.novel.source.NovelSourceManager
import reikai.presentation.recents.EmittingPreferenceStore
import reikai.presentation.translate.BrowseTitlesModel
import reikai.presentation.translate.DetailsTranslationModel
import reikai.translate.engine.EngineSelection
import reikai.translate.engine.EngineTransport
import reikai.translate.engine.Readiness
import reikai.translate.engine.TagHandling
import reikai.translate.engine.TranslationEngine
import reikai.translate.engine.TranslationRequest
import reikai.translate.engine.TranslationResult
import reikai.util.resetVirtualDispatchers
import reikai.util.virtualDispatchers

/** Titles in browse and on a details page, translated for display in batches, manga and novels alike. */
class TitleTranslatorTest {

    private class Engine(override val isOffline: Boolean = false) : TranslationEngine {
        override val id = 9L
        override val name = "Engine"
        override val requiresApiKey = false
        override val tags = TagHandling.AS_WRITTEN
        val requests = mutableListOf<List<String>>()
        val froms = mutableListOf<String>()
        var readiness = Readiness.READY
        var fail = false

        // The title whose request fails, each title then sent alone, as a later batch failing does
        var failsFrom: String? = null

        // The language the engine does not translate
        var refuses: String? = null
        override val batchCount get() = if (failsFrom != null) 1 else Int.MAX_VALUE
        var echoes = emptySet<String>()
        var blanks = emptySet<String>()

        // Answered in formatting tags, as a model told of them does to a line with none
        var tagged = emptySet<String>()
        var halfTagged = emptySet<String>()
        var gate: kotlinx.coroutines.CompletableDeferred<Unit>? = null
        override var cacheKey = "engine"

        /** The model the engine is switched to while a request is out. */
        var switchedTo: String? = null

        override suspend fun readiness(from: String, to: String) = readiness

        override suspend fun translate(request: TranslationRequest): TranslationResult {
            requests += request.texts
            froms += request.from
            gate?.await()
            switchedTo?.let { cacheKey = it }
            if (fail || failsFrom in request.texts || request.from == refuses) return TranslationResult.Error("down")
            val answers = request.texts.map {
                when (it) {
                    in echoes -> it
                    in blanks -> ""
                    in tagged -> "<b1>${request.to.uppercase()} $it</b1>"
                    in halfTagged -> "<b>${request.to.uppercase()} $it"
                    else -> "${request.to.uppercase()} $it"
                }
            }
            return TranslationResult.Success(answers)
        }
    }

    private class Cache : TranslationCacheRepository {
        val rows = mutableMapOf<String, String>()
        override suspend fun get(keys: Collection<String>) = rows.filterKeys { it in keys }
        override suspend fun put(entries: Map<String, String>, chapter: CachedChapter?) = rows.putAll(entries)
        override suspend fun forget(
            keys: Collection<String>,
            chapters: Collection<CachedChapter>,
        ) {
            val _ = rows.keys.removeAll(keys.toSet())
        }
        override suspend fun clear() = rows.clear()
    }

    private var engine = Engine()
    private var engineSetUp = true
    private val preferences = TranslationPreferences(EmittingPreferenceStore()).apply {
        enabled().set(true)
        translateTitles().set(true)
        targetLanguage().set("en")
    }
    private val cache = Cache()
    private val settings = FakeEntryTranslationSettings()
    private val modelsReady = MutableSharedFlow<Unit>()
    private val translator: TitleTranslator get() {
        val engines = object : EngineSelection {
            override fun selected() = engine.takeIf { engineSetUp }
        }
        return translatorOver(engines, mockk())
    }

    private fun translatorOver(engines: EngineSelection, novelSources: NovelSourceManager) = TitleTranslator(
        preferences,
        engines,
        TranslationPlanning(preferences, engines, FakeGlossaryRepository(), mockk(relaxed = true)),
        TranslationStorage(cache, mockk(), NoPendingCarries),
        languagesOver(novelSources),
        EchoedAnswers { null },
        PaidRequests(),
    )

    @BeforeEach
    fun setUp() {
        virtualDispatchers()
    }

    @AfterEach
    fun tearDown() = resetVirtualDispatchers()

    @ParameterizedTest(name = "{0}: stale {1}")
    @CsvSource("target language, true", "engine set up, true", "titles switched off, true", "request delay, false")
    fun `titles shown go stale when a setting that decides them changes`(change: String, stale: Boolean) = runTest {
        val titles = translator
        var changes = 0
        val watching = launch { titles.settingsChanges.collect { changes++ } }
        runCurrent()

        when (change) {
            "target language" -> preferences.targetLanguage().set("de")
            "engine set up" -> {
                engineSetUp = false
                preferences.deepLApiKey().set("")
            }
            "titles switched off" -> preferences.translateTitles().set(false)
            else -> preferences.requestDelayMs().set(2_000)
        }
        runCurrent()
        watching.cancel()

        (changes == 1) shouldBe stale
    }

    // Asked again once in the same pass, as every unit a request leaves unanswered is, then left out
    @ParameterizedTest(name = "answered {0}, cached before: {1}")
    @CsvSource("untranslated, false", "untranslated, true", "blank, false", "blank, true", "half a tag, false")
    fun `a title answered untranslated, blank or with half a tag is not shown and is asked again once`(
        answered: String,
        cachedBefore: Boolean,
    ) = runTest {
        val answer = if (answered == "blank") "" else "나"
        if (cachedBefore) {
            cache.rows[listOf("title", engine.cacheKey, "ko", "en", Hash.sha256("나")).joinToString("|")] = answer
        }
        when (answered) {
            "blank" -> engine.blanks = setOf("나")
            "untranslated" -> engine.echoes = setOf("나")
            else -> engine.halfTagged = setOf("나")
        }

        val shown = translator.translate(listOf("가", "나"), "ko", engine).translations

        (shown.keys to engine.requests.flatten().count { it == "나" }) shouldBe (setOf("가") to 2)
    }

    @Test
    fun `a title answered in tags it does not have is shown and kept without them`() = runTest {
        engine.tagged = setOf("나")

        val shown = translator.translate(listOf("가", "나"), "ko", engine).translations

        shown shouldBe mapOf("가" to "EN 가", "나" to "EN 나")
        cache.rows.values.toSet() shouldBe setOf("EN 가", "EN 나")
    }

    @Test
    fun `titles are sent once in one batch, then read from the cache`() = runTest {
        val first = translator.translate(listOf("가", "나"), "ko", engine)
        val second = translator.translate(listOf("나", "가"), "ko", engine)

        (engine.requests to second) shouldBe (listOf(listOf("가", "나")) to first)
    }

    @Test
    fun `titles answered before a later batch failed are kept, and only the rest asked again`() = runTest {
        engine.failsFrom = "나"
        val first = translator.translate(listOf("가", "나"), "ko", engine)
        engine.failsFrom = null

        val _ = translator.translate(listOf("가", "나"), "ko", engine)

        (first.translations to engine.requests.last()) shouldBe (mapOf("가" to "EN 가") to listOf("나"))
    }

    @ParameterizedTest(name = "{0} from {1}")
    @CsvSource("network, en", "device, auto")
    fun `titles already in the target language, or of no language on the device, are left alone`(
        kind: String,
        from: String,
    ) = runTest {
        engine = Engine(isOffline = kind == "device")

        (translator.translate(listOf("가"), from, engine).translations to engine.requests) shouldBe
            (emptyMap<String, String>() to emptyList<List<String>>())
    }

    @Test
    fun `titles answered after the engine's model changed mid-request are neither stored nor shown`() = runTest {
        engine.switchedTo = "another model"

        val shown = translator.translate(listOf("가"), "ko", engine)

        (shown.translations to cache.rows) shouldBe (emptyMap<String, String>() to emptyMap<String, String>())
    }

    @Test
    fun `titles the engine failed on come back with its reason`() = runTest {
        engine.fail = true

        translator.translate(listOf("가"), "ko", engine).error shouldBe TranslationResult.Error("down").code
    }

    @Test
    fun `a title shown while its language model downloaded is asked again once it lands`() = runTest {
        val model = BrowseTitlesModel(translatorFor("ko"))
        engine.readiness = Readiness.DOWNLOADING
        model.shown(KO, "a", "가")
        advanceUntilIdle()

        engine.readiness = Readiness.READY
        modelsReady.emit(Unit)
        advanceUntilIdle()

        model.titles.value["a"] shouldBe "EN 가"
    }

    @Test
    fun `a new target language asks for every title again in it`() = runTest {
        val model = BrowseTitlesModel(translatorFor("ko"))
        model.shown(KO, "a", "가")
        advanceUntilIdle()

        preferences.targetLanguage().set("de")
        advanceUntilIdle()

        model.titles.value["a"] shouldBe "DE 가"
    }

    @Test
    fun `a row failed twice is not asked for again with later rows`() = runTest {
        val model = BrowseTitlesModel(translatorFor("ko"))
        engine.fail = true
        listOf("a" to "가", "b" to "나").forEach { (key, title) ->
            model.shown(KO, key, title)
            advanceUntilIdle()
        }
        engine.requests.clear()

        model.shown(KO, "c", "다")
        advanceUntilIdle()

        engine.requests shouldBe listOf(listOf("나", "다"))
    }

    @Test
    fun `an answer for a title a row no longer shows is not put on that row`() = runTest {
        val model = BrowseTitlesModel(translatorFor("ko"))
        engine.gate = kotlinx.coroutines.CompletableDeferred()
        model.shown(KO, "a", "가")
        advanceTimeBy(1_000)

        model.shown(KO, "a", "나")
        engine.gate!!.complete(Unit)
        advanceUntilIdle()

        model.titles.value["a"] shouldBe "EN 나"
    }

    @Test
    fun `a row whose title changes on screen is asked for the new one`() = runTest {
        val model = BrowseTitlesModel(translatorFor("ko"))
        model.shown(KO, "a", "가")
        advanceUntilIdle()

        model.shown(KO, "a", "나")
        advanceUntilIdle()

        model.titles.value["a"] shouldBe "EN 나"
    }

    @Test
    fun `a row whose batch failed is asked again with the next`() = runTest {
        val model = BrowseTitlesModel(translatorFor("ko"))
        engine.fail = true
        model.shown(KO, "a", "가")
        advanceUntilIdle()

        engine.fail = false
        model.shown(KO, "b", "나")
        advanceUntilIdle()

        model.titles.value shouldBe mapOf("a" to "EN 가", "b" to "EN 나")
    }

    @Test
    fun `a batch asks for sixty rows at most, the latest shown`() = runTest {
        val model = BrowseTitlesModel(translatorFor("ko"))
        engine.fail = true
        (1..70).forEach { model.shown(KO, "$it", "가$it") }
        advanceUntilIdle()
        engine.requests.clear()

        engine.fail = false
        model.shown(KO, "71", "가71")
        advanceUntilIdle()

        // The ones left over follow in a batch of their own, with no new row to set it off
        engine.requests.map { it.size } shouldBe listOf(60, 11)
        engine.requests.first().last() shouldBe "가71"
    }

    @Test
    fun `a new target language asks for every row shown, over the cap too`() = runTest {
        val model = BrowseTitlesModel(translatorFor("ko"))
        (1..130).forEach { model.shown(KO, "$it", "가$it") }
        advanceUntilIdle()

        preferences.targetLanguage().set("de")
        advanceUntilIdle()

        model.titles.value.values.count { it.startsWith("DE ") } shouldBe 130
    }

    @Test
    fun `an engine that answers nothing is not asked for the rows over the cap`() = runTest {
        val model = BrowseTitlesModel(translatorFor("ko"))
        engine.fail = true

        (1..130).forEach { model.shown(KO, "$it", "가$it") }
        advanceUntilIdle()

        engine.requests.map { it.size } shouldBe listOf(60)
    }

    // The latest sixty rows need nothing, so they take no place in a batch from the rows before them
    @Test
    fun `rows already in the reading language leave the batch to the rows that are not`() = runTest {
        val model = BrowseTitlesModel(translatorFor("ko", mapOf("en-source" to "en")))
        (1..20).forEach { model.shown(KO, "$it", "가$it") }
        (21..80).forEach { model.shown(SourceKey.Novel("en-source"), "$it", "Title $it") }

        // One batch's wait and no second
        advanceTimeBy(400)

        engine.requests.map { it.size } shouldBe listOf(20)
        model.titles.value.size shouldBe 20
    }

    // An engine that hands every title of a batch back is working, unlike one that failed
    @Test
    fun `a batch answered with no translation does not hold back the rows over the cap`() = runTest {
        val model = BrowseTitlesModel(translatorFor("ko"))
        engine.echoes = (11..70).map { "가$it" }.toSet()

        (1..70).forEach { model.shown(KO, "$it", "가$it") }
        advanceUntilIdle()

        model.titles.value.keys shouldBe (1..10).map { "$it" }.toSet()
    }

    @ParameterizedTest(name = "the row the engine refuses came on screen {0}")
    @CsvSource("first, 1", "last, 100")
    fun `one refused language does not hold back the rows of the others`(order: String, refused: Int) = runTest {
        val model = BrowseTitlesModel(translatorFor("ko", mapOf("th-source" to "th")))
        engine.refuses = "th"

        (1..100).forEach { model.shown(if (it == refused) SourceKey.Novel("th-source") else KO, "$it", "가$it") }
        advanceUntilIdle()

        model.titles.value.keys shouldBe ((1..100) - refused).map { "$it" }.toSet()
        // Tried twice at most, so a refused row never keeps the batches coming
        (engine.froms.count { it == "th" } <= 2) shouldBe true
    }

    @Test
    fun `an engine let go while a batch looks up its languages leaves no title of its on a row`() = runTest {
        val lookup = kotlinx.coroutines.CompletableDeferred<Unit>()
        val engines = object : EngineSelection {
            override fun selected() = engine.takeIf { engineSetUp }
        }
        val sources = mockk<NovelSourceManager> {
            io.mockk.coEvery { langOf(any()) } coAnswers {
                lookup.await()
                "ko"
            }
        }
        val model = BrowseTitlesModel(translatorOver(engines, sources))
        model.shown(KO, "a", "가")
        advanceTimeBy(1_000)

        engineSetUp = false
        preferences.deepLApiKey().set("")
        runCurrent()
        lookup.complete(Unit)
        advanceUntilIdle()

        model.titles.value shouldBe emptyMap()
    }

    // A rotation runs the open dialog's ask again; the model outlives the dialog, so closing it has to forget
    @Test
    fun `a dialog asking the same again asks nothing, and one opened after a close starts afresh`() = runTest {
        val sources = mockk<NovelSourceManager> { io.mockk.coEvery { langOf("ko") } returns "ko" }
        val novel = Novel.create().copy(id = 1, source = "ko", url = "/n")
        val model = DetailsTranslationModel(translatorFor("ko"), languagesOver(sources, novel))
        engine.fail = true
        val ask = { model.translate(EntryId.Novel(1), "본문", null, emptyList(), null) }
        ask()
        advanceUntilIdle()

        ask()
        advanceUntilIdle()
        val rotated = engine.requests.size
        model.close()
        val closed = model.translation.value
        ask()
        advanceUntilIdle()

        Triple(rotated, closed, engine.requests.size) shouldBe Triple(1, null, 2)
    }

    @Test
    fun `a batch out as the target language changes leaves no title in the language before`() = runTest {
        val model = BrowseTitlesModel(translatorFor("ko"))
        engine.gate = kotlinx.coroutines.CompletableDeferred()
        model.shown(KO, "a", "가")
        advanceTimeBy(1_000)

        preferences.targetLanguage().set("de")
        engine.gate!!.complete(Unit)
        advanceUntilIdle()

        model.titles.value shouldBe mapOf("a" to "DE 가")
    }

    @Test
    fun `a page of rows coming on screen together costs one request, later ones the next`() = runTest {
        val model = BrowseTitlesModel(translatorFor("ko"))

        listOf("a" to "가", "b" to "나", "c" to "다").forEach { (key, title) -> model.shown(KO, key, title) }
        advanceUntilIdle()
        model.shown(KO, "d", "라")
        advanceUntilIdle()

        (engine.requests to model.titles.value["d"]) shouldBe
            (listOf(listOf("가", "나", "다"), listOf("라")) to "EN 라")
    }

    @Test
    fun `rows of sources in two languages go out as one request each`() = runTest {
        val model = BrowseTitlesModel(translatorFor("ko", mapOf("ja-source" to "ja")))

        model.shown(KO, "a", "가")
        model.shown(SourceKey.Novel("ja-source"), "b", "あ")
        advanceUntilIdle()

        (engine.requests.toSet() to model.titles.value) shouldBe
            (setOf(listOf("가"), listOf("あ")) to mapOf("a" to "EN 가", "b" to "EN あ"))
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource("local, ja, ", "all, , ja")
    fun `a novel's passage goes to a device engine in the language its chapters are read in`(
        source: String,
        filesLanguage: String?,
        textLanguage: String?,
    ) = runTest {
        engine = Engine(isOffline = true)
        val sources = mockk<NovelSourceManager> {
            io.mockk.coEvery { langOf(source) } returns if (source == LocalNovelSource.ID) "other" else source
        }
        val novel = Novel.create().copy(id = 1, source = source, url = "/n")
        val model = DetailsTranslationModel(
            translatorFor("other"),
            languagesOver(sources, novel, filesLanguage, textLanguage),
        )

        model.translate(EntryId.Novel(1), "本文", null, emptyList(), null)
        advanceUntilIdle()

        model.translation.value?.title shouldBe "EN 本文"
    }

    @Test
    fun `a passage is read in the language of the chapter it was selected from`() = runTest {
        val sources = mockk<NovelSourceManager> { io.mockk.coEvery { langOf("all") } returns "all" }
        val novel = Novel.create().copy(id = 1, source = "all", url = "/n")
        val model = DetailsTranslationModel(
            translatorFor("other"),
            languagesOver(sources, novel, identify = { if (it.contains("한국어")) "ko" else null }),
        )

        model.translate(EntryId.Novel(1), "Kim", null, emptyList(), "<p>한국어 본문</p>")
        advanceUntilIdle()

        engine.froms shouldBe listOf("ko")
    }

    private companion object {
        val KO = SourceKey.Novel("ko-source")
    }

    // A translator whose sources write in [language] but those [languages] names, without a source manager to ask
    private fun translatorFor(language: String, languages: Map<String, String> = emptyMap()) = translatorOver(
        object : EngineSelection {
            override fun selected() = engine
            override val modelsChanged = this@TitleTranslatorTest.modelsReady
        },
        mockk { io.mockk.coEvery { langOf(any()) } answers { languages[firstArg()] ?: language } },
    )

    // [novel] stored with its files in [filesLanguage], its text read as [textLanguage]
    private fun languagesOver(
        novelSources: NovelSourceManager,
        novel: Novel? = null,
        filesLanguage: String? = null,
        textLanguage: String? = null,
        identify: (String) -> String? = { textLanguage },
    ): SeriesLanguage {
        val localLanguages = mockk<LocalNovelLanguageRepository>()
        io.mockk.coEvery { localLanguages.get(any()) } returns filesLanguage
        return SeriesLanguage(
            preferences,
            SeriesTranslationSettings(settings, FakeEpochFiles(), PassThroughTransactions),
            mockk(),
            mockk { io.mockk.coEvery { getById(any()) } returns novel },
            mockk(),
            novelSources,
            localLanguages,
            { identify(it) },
        )
    }

    @Test
    fun `a title of sound marks alone is shown as its punctuation, asking nothing`() = runTest {
        translator.translate(listOf("っ！"), "ja", engine).translations shouldBe mapOf("っ！" to "！")

        engine.requests shouldBe emptyList()
    }
}
