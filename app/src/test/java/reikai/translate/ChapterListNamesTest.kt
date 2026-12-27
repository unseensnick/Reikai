@file:OptIn(EngineTransport::class)

package reikai.translate

import android.media.MediaScannerConnection
import com.hippo.unifile.UniFile
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.MethodSource
import org.junit.jupiter.params.provider.ValueSource
import reikai.domain.db.PassThroughTransactions
import reikai.domain.entry.EntryId
import reikai.domain.library.StoredType
import reikai.domain.local.MovedChapter
import reikai.domain.local.PendingCarries
import reikai.domain.local.PendingCarry
import reikai.domain.novel.NovelRepository
import reikai.domain.novel.model.Novel
import reikai.domain.novel.model.NovelChapter
import reikai.domain.translate.EntryTranslationSettings
import reikai.domain.translate.FakeEntryTranslationSettings
import reikai.domain.translate.FakeGlossaryRepository
import reikai.domain.translate.GlossaryTerm
import reikai.domain.translate.MemoryTranslationCache
import reikai.domain.translate.NoPendingCarries
import reikai.domain.translate.TranslationPreferences
import reikai.novel.content.NovelChapterContent
import reikai.presentation.recents.EmittingPreferenceStore
import reikai.translate.engine.EngineSelection
import reikai.translate.engine.EngineTransport
import reikai.translate.engine.Readiness
import reikai.translate.engine.Spending
import reikai.translate.engine.TagHandling
import reikai.translate.engine.TranslationEngine
import reikai.translate.engine.TranslationRequest
import reikai.translate.engine.TranslationResult
import reikai.util.stubUniFileStatics
import reikai.util.unstubUniFileStatics
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.storage.service.StorageManager
import java.io.File
import kotlin.time.Instant

/** A chapter's name bought from the series' chapter list and with the chapter, one kept for both, on a real disk. */
class ChapterListNamesTest {

    @TempDir
    lateinit var root: File

    @BeforeEach
    fun stubStatics() {
        stubUniFileStatics()
        mockkStatic(MediaScannerConnection::class)
        every { MediaScannerConnection.scanFile(any(), any(), any(), any()) } just Runs
    }

    @AfterEach
    fun restoreStatics() {
        unstubUniFileStatics()
        unmockkStatic(MediaScannerConnection::class)
    }

    // One that charges and reads a prompt, so its keys hold the series too
    private class Engine(override val name: String, override var cacheKey: String) : TranslationEngine {
        override val id = 9L
        override val requiresApiKey = true
        override val isOffline = false
        override var batchCount = Int.MAX_VALUE
        var unready = emptySet<String>()
        var unsupported = emptySet<String>()
        override suspend fun supports(from: String, to: String) = from !in unsupported
        override suspend fun readiness(from: String, to: String) =
            if (from in unready) Readiness.UNSUPPORTED else Readiness.READY
        override val tags = TagHandling.AS_WRITTEN
        override val takesPrompt = true
        val requests = mutableListOf<List<String>>()
        var gate: CompletableDeferred<Unit>? = null
        var blanks = emptySet<String>()
        var onRequest: () -> Unit = {}
        var version = ""
        override var chargesPerUse = true

        // Left as they are where other text is sent with them
        var asItWas = emptySet<String>()

        // How a request of many names is answered, by what each was sent
        var listed: (List<String>) -> List<String?> = { sent -> sent.map(::told) }

        // How many of a request's texts its answer reaches, null for all
        var cutAfter: Int? = null

        fun told(text: String) = if (text in blanks) "" else "$name$version $text"

        override suspend fun translate(request: TranslationRequest): TranslationResult {
            // As every network engine does once its request is built
            currentCoroutineContext()[SpendGate]?.check(this)
            requests += request.texts
            onRequest()
            gate?.await()
            val answers = if (request.byName) {
                listed(request.texts)
            } else {
                request.texts.map { text ->
                    text.takeIf {
                        it in
                            asItWas &&
                            request.texts.size > 1
                    }
                        ?: told(text)
                }
            }
            val cut = cutAfter ?: return TranslationResult.Success(answers)
            return TranslationResult.Success(
                answers.mapIndexed { i, answer -> answer.takeIf { i < cut } },
                broken = TranslationResult.Broken.CUT_OFF,
            )
        }
    }

    private val first = Engine("First", "first")
    private val second = Engine("Second", "second")
    private var engine = first
    private var spare: TranslationEngine? = null
    private val engines = object : EngineSelection {
        override fun selected() = engine
        override fun backup() = spare
    }
    private val rows = MemoryTranslationCache()

    // The phone's clock, still unless a test moves it, so nothing here may hang on time passing
    private var wall = 1L
    private val glossary = FakeGlossaryRepository()
    private val settings = FakeEntryTranslationSettings()
    private val paid = PaidRequests()
    private val preferences = TranslationPreferences(EmittingPreferenceStore()).apply {
        enabled().set(true)
        translateNovels().set(true)
        targetLanguage().set("en")
    }
    private val spellings = FakeSpellings()
    private val planning = TranslationPlanning(preferences, engines, glossary, mockk(relaxed = true), spellings)
    private var identifiedAs: String? = null
    private var sourceLanguage = "ko"

    private var pending: PendingCarries = NoPendingCarries

    /** The folder, refusing names files while told to. */
    private class Refusable(private val files: TranslationFiles) : TranslationFiles by files {
        var refuses = false
        var reads = 0

        override suspend fun readNames(chapters: List<TranslatedChapter>, to: String, afresh: Boolean): KeptNames? {
            reads++
            return files.readNames(chapters, to, afresh)
        }

        override suspend fun writeNames(names: Map<TranslatedChapter, Collection<NameAnswer>>, to: String) =
            !refuses && files.writeNames(names, to)
    }

    /** The app as it starts: only the database's rows and the folder outlive it. */
    private inner class App(scope: TestScope, at: File = root) {
        val folder = TranslationFolder(
            mockk(),
            mockk<StorageManager> {
                every { getTranslationsDirectory() } returns UniFile.fromFile(at)
                every { changes } returns MutableSharedFlow()
            },
        )
        val files = Refusable(folder)
        val storage = TranslationStorage(rows, files, pending, clock = AnswerClock { wall })
        private val echoes = EchoedAnswers { null }
        private val seriesSettings = SeriesTranslationSettings(settings, files, PassThroughTransactions)
        private val translator = ChapterTranslator(scope, storage, glossary, echoes, paid)
        val names = ChapterNameTranslation(preferences, planning, seriesSettings, translator, storage) { identifiedAs }
        private val novels = mockk<NovelRepository> { coEvery { getById(1L) } returns NOVEL }
        private val languages = SeriesLanguage(
            preferences,
            seriesSettings,
            mockk {
                coEvery { getMangaByIds(any()) } answers {
                    val id = firstArg<List<Long>>().single()
                    listOf(Manga.create().copy(id = id, source = if (id == 3L) 8L else 7L))
                }
            },
            novels,
            mockk {
                coEvery { get(7L) } returns mockk { every { lang } answers { sourceLanguage } }
                coEvery { get(8L) } returns mockk { every { lang } returns "ja" }
            },
            mockk { coEvery { langOf("src") } answers { sourceLanguage } },
            mockk(),
            { identifiedAs },
        )
        val list = ChapterListNames(scope, names, storage, echoes, paid, languages, planning)
        private val service = ChapterTranslationService(
            preferences,
            engines,
            translator,
            storage,
            novels,
            languages,
            settings,
            seriesSettings,
            glossary,
            { identifiedAs },
            planning,
            names,
            TranslationRun(scope, translator, storage, names),
            mockk(relaxed = true),
            scope.backgroundScope,
        )

        suspend fun fromList(
            vararg chapters: TranslatedChapter,
            consent: Consent = agreed(),
            to: String = "en",
            limit: Int = 1000,
        ) =
            list.start(chapters.toList(), consent, limit, to).progress.first { it.end != null }

        suspend fun kept(vararg chapters: TranslatedChapter) = list.look(chapters.toList(), "en").names

        suspend fun name(
            chapter: TranslatedChapter,
            to: String = "en",
            consent: Consent = agreed(),
            from: String = "ko",
        ) =
            names.translate(chapter, from, to, TranslationCaller(consent) { true })

        suspend fun read(text: NovelChapterContent = TEXT, name: String = NAME, consent: Consent = agreed()) =
            service.translate(NOVEL_ROW.copy(name = name), text, consent) { true }

        suspend fun readRow(row: NovelChapter, text: NovelChapterContent, consent: Consent = agreed()) =
            service.translate(row, text, consent) { true }

        // As the chapter's own run asks it: a manga's name alone, a novel's with its text or alone by the setting
        suspend fun withChapter(type: StoredType) {
            if (type == StoredType.MANGA) {
                val _ = name(MANGA)
            } else {
                val _ = read()
            }
        }
    }

    private fun agreed() = Consent.Agreed(Tap()) { Payees(Spending.payee(engine)) }

    private fun chapterOf(type: StoredType) =
        if (type == StoredType.MANGA) MANGA else translatedChapter(NOVEL, NOVEL_ROW)

    private val timesSent get() = (first.requests + second.requests).flatten().count { it == NAME || it == SWAPPED }

    enum class Since(val times: Int) {
        NOTHING(1),
        CACHE_GONE(1),
        FILES_GONE(1),
        LEARNED_NAME(1),
        ENGINE(1),
        ENGINE_AND_CACHE_GONE(1),
        MODEL(1),
        PROMPT(1),
        NOW_THE_BACKUP(1),
        SOURCE_LANGUAGE(1),

        // A name the user corrects is meant to reach the text, so it is asked for anew
        GLOSSARY_TERM(2),
    }

    private suspend fun change(since: Since, type: StoredType) {
        when (since) {
            Since.NOTHING -> Unit
            Since.CACHE_GONE -> rows.clear()
            Since.FILES_GONE -> root.listFiles().orEmpty().forEach { it.deleteRecursively() }
            Since.LEARNED_NAME -> glossary.learn(type, 1L, listOf(GlossaryTerm("서윤", "Seoyun", learned = true)))
            Since.GLOSSARY_TERM -> glossary.put(type, 1L, GlossaryTerm("서윤", "Seo-yun"))
            Since.ENGINE -> engine = second
            Since.ENGINE_AND_CACHE_GONE -> {
                engine = second
                rows.clear()
            }
            Since.MODEL -> first.cacheKey = "first-other-model"
            Since.PROMPT -> preferences.promptTone().set("formal")
            Since.NOW_THE_BACKUP -> {
                engine = second
                spare = first
            }
            Since.SOURCE_LANGUAGE -> sourceLanguage = "ja"
        }
    }

    @ParameterizedTest(name = "{0}, names apart {1}, list first {2}, toggled {3}, then {4}")
    @MethodSource("cases")
    fun `a name bought one way is found the other`(
        type: StoredType,
        apart: Boolean,
        listFirst: Boolean,
        toggled: Boolean,
        since: Since,
    ) = runTest {
        preferences.translateChapterNames().set(apart)
        val before = App(this)
        if (listFirst) before.fromList(chapterOf(type)) else before.withChapter(type)
        val bought = timesSent
        if (toggled) preferences.translateChapterNames().set(!apart)
        change(since, type)

        val after = App(this)
        if (listFirst) after.withChapter(type) else after.fromList(chapterOf(type))

        (bought to timesSent) shouldBe (1 to since.times)
    }

    // The chapter's text is identified, and the list by its names, so both are read as one language
    @ParameterizedTest(name = "list first {0}, names apart {1}, files gone {2}")
    @CsvSource(
        "true, false, false",
        "false, false, false",
        "true, true, false",
        "false, true, false",
        "true, false, true",
        "false, false, true",
        "true, true, true",
        "false, true, true",
    )
    fun `a source of many languages finds the name either way`(listFirst: Boolean, apart: Boolean, gone: Boolean) =
        runTest {
            sourceLanguage = "all"
            identifiedAs = "ko"
            preferences.translateChapterNames().set(apart)
            val novel = chapterOf(StoredType.NOVELS)
            App(this).let { if (listFirst) it.fromList(novel) else it.withChapter(StoredType.NOVELS) }
            if (gone) change(Since.FILES_GONE, StoredType.NOVELS)

            App(this).let { if (listFirst) it.withChapter(StoredType.NOVELS) else it.fromList(novel) }

            timesSent shouldBe 1
        }

    @ParameterizedTest(name = "source {0}, identified {1}, name {2}")
    @CsvSource("all, en, The Beginning", "all,, 제1장 서윤", "ko, en, Side Story")
    fun `a list in no language that can be told, or already in the reader's, asks for nothing`(
        source: String,
        identified: String?,
        name: String,
    ) = runTest {
        sourceLanguage = source
        identifiedAs = identified

        App(this).fromList(translatedChapter(NOVEL, NOVEL_ROW.copy(name = name)))

        first.requests shouldBe emptyList()
    }

    @Test
    fun `a merged series' rows are asked per source, each found by its own chapter`() = runTest {
        val other = TranslatedSeries.manga(2, 8, "/other").chapter(20, NAME, "/o/1")
        val app = App(this)

        app.fromList(MANGA)
        app.fromList(other)
        val asked = timesSent
        listOf(MANGA, other).forEach { val _ = app.name(it) }

        // An engine reading a names list answers each series apart, as every unit of a chapter is
        (asked to timesSent) shouldBe (2 to 2)
    }

    // Combine keeps a chapter keyed by the series it came from, so one key for a whole list would miss it
    @Test
    fun `a chapter carried in from another series goes in the same request and is found by its own chapter`() =
        runTest {
            settings.stored(StoredType.MANGA)[1L] = EntryTranslationSettings(chapterKeyedAs = mapOf("/c/2" to "/was"))
            val carried = SERIES.chapter(11, "제2장 서윤", "/c/2")
            val app = App(this)

            app.fromList(MANGA, carried)
            listOf(MANGA, carried).forEach { val _ = app.name(it) }

            first.requests shouldBe listOf(listOf(NAME, "제2장 서윤"))
        }

    // The chapter's text goes out while the list's names are, its name waiting for them
    @Test
    fun `a chapter opened while its list asks pays for the name once`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val out = List(2) { CompletableDeferred<Unit>() }
        first.gate = gate
        first.onRequest = { out[first.requests.lastIndex].complete(Unit) }
        val app = App(this)
        val list = async { app.fromList(chapterOf(StoredType.NOVELS)) }
        out[0].await()
        val chapter = async { app.read() }
        out[1].await()
        gate.complete(Unit)
        val _ = list.await()

        (timesSent to chapter.await().title) shouldBe (1 to "First $NAME")
    }

    // One question by one key is what makes either wait for the other
    @ParameterizedTest(name = "{0}, names apart {1}")
    @CsvSource("MANGA, false", "MANGA, true", "NOVELS, false", "NOVELS, true")
    fun `the list asks for a name under its chapter's own key`(type: StoredType, apart: Boolean) = runTest {
        preferences.translateChapterNames().set(apart)
        App(this).withChapter(type)
        val own = rows.rows.keys.toSet()
        rows.clear()
        root.listFiles().orEmpty().forEach { it.deleteRecursively() }
        App(this).fromList(chapterOf(type))

        (rows.rows.keys - own) shouldBe emptySet()
    }

    @Test
    fun `many names go in few requests, and a second look finds every one`() = runTest {
        val chapters = many(50)

        App(this).fromList(*chapters)
        rows.clear()
        val again = App(this).list.look(chapters.toList(), "en")

        first.requests.map { it.size } shouldBe listOf(20, 20, 10)
        (again.names.size to again.missing) shouldBe (50 to 0)
    }

    // The process gone between two requests, the folder with it: what the database took is all there is
    @Test
    fun `names bought before a kill are found, and filed at the next tap though not as the list is opened`() = runTest {
        val chapters = many(40)
        first.onRequest = { if (first.requests.size == 2) error("killed") }
        App(this).fromList(*chapters)
        first.onRequest = {}
        root.listFiles().orEmpty().forEach { it.deleteRecursively() }

        val seen = App(this).kept(*chapters)
        val written = root.walk().any { it.isFile && it.name.startsWith("names.") }
        App(this).fromList(*chapters)
        rows.clear()

        (seen.size to written) shouldBe (20 to false)
        App(this).kept(*chapters).size shouldBe 40
        first.requests.flatten().size shouldBe 60
    }

    // Else a chapter opened after its translation was deleted would show the name the user deleted
    @ParameterizedTest(name = "{0}")
    @CsvSource("Delete translation, 1", "Delete translation of the series, 0", "Clear translations, 0")
    fun `a name bought from the list goes with its translation`(verb: String, left: Int) = runTest {
        val other = SERIES.chapter(11, "제2장", "/c/2")
        val app = App(this)
        app.fromList(MANGA, other)

        val whole = when (verb) {
            "Clear translations" -> app.storage.clear()
            "Delete translation" -> app.storage.forget(listOf(MANGA)) {}
            else -> app.storage.forget(listOf(MANGA, other)) {}
        }

        whole shouldBe true
        App(this).kept(MANGA, other)?.keys shouldBe setOf(11L).take(left).toSet()
    }

    // What the user deletes while its request is out was asked under a plan the delete ended
    @Test
    fun `a name whose chapter is deleted while it is asked for is kept nowhere`() = runTest {
        val app = App(this)
        val asked = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        first.gate = gate
        first.onRequest = { asked.complete(Unit) }
        val list = async { app.fromList(MANGA) }
        asked.await()

        val _ = app.storage.forget(listOf(MANGA)) {}
        gate.complete(Unit)
        val _ = list.await()

        listOf(app, App(this)).map { it.kept(MANGA) } shouldBe List(2) { emptyMap() }
    }

    // The app moves no files when the storage location changes: the new place fills from the cache
    @Test
    fun `a storage folder changed for an empty one gets the names from the cache`() = runTest {
        val moved = File(root, "moved").apply { mkdirs() }
        App(this).fromList(MANGA)

        App(this, moved).fromList(MANGA)
        rows.clear()

        App(this, moved).kept(MANGA) shouldBe mapOf(10L to "First $NAME")
        timesSent shouldBe 1
    }

    @Test
    fun `a name answered to no use is not asked again under the page's one tap`() = runTest {
        first.blanks = setOf(NAME)
        val consent = agreed()
        val app = App(this)

        repeat(2) { app.fromList(MANGA, consent = consent) }

        timesSent shouldBe 1
    }

    // Those it never reached are asked for again, by the list's next tap or by their chapter's own
    @Test
    fun `an answer cut off costs the names it gave nothing, and the next tap asks for the rest`() = runTest {
        val chapters = many(30)
        val app = App(this)
        first.cutAfter = 12
        val end = app.fromList(*chapters).end
        first.cutAfter = null

        val _ = app.name(chapters[12])
        val names = app.fromList(*chapters).look.names

        end shouldBe ChapterListNames.End.Failed(TranslationResult.ErrorCode.CUT_OFF)
        first.requests.map { it.size } shouldBe listOf(20, 1, 17)
        names.size shouldBe 30
    }

    @ParameterizedTest(name = "names apart {0}, list {1}")
    @CsvSource("false, false", "false, true", "true, false", "true, true")
    fun `an answer kept before keys were what is sent is found, its name with stray spaces`(
        apart: Boolean,
        list: Boolean,
    ) =
        runTest {
            preferences.translateChapterNames().set(apart)
            settings.stored(StoredType.MANGA)[1L] = EntryTranslationSettings(epoch = "old")
            val chapter = SERIES.chapter(10, " $NAME ", "/c/1")
            val app = App(this)
            val spec = app.names.specs(listOf(chapter), "ko", "en")!!.single()
            rows.rows[ChapterTranslator.legacyKey(spec, " $NAME ")!!] = "Old"

            if (list) app.fromList(chapter).look.names shouldBe mapOf(10L to "Old")
            app.name(chapter) shouldBe "Old"
            timesSent shouldBe 0
        }

    @Test
    fun `two chapters of one name are paid for once, and a delete of one leaves the name they share`() = runTest {
        val a = SERIES.chapter(10, NAME, "/c/1")
        val b = SERIES.chapter(11, NAME, "/c/2")
        val app = App(this)
        app.fromList(a, b)
        val _ = app.storage.forget(listOf(a)) {}

        (timesSent to App(this).kept(a, b).keys) shouldBe (1 to setOf(10L, 11L))
    }

    @ParameterizedTest(name = "names apart {0}, name bought {1}, then its chapter failed {2}")
    @CsvSource("false, false, false", "false, true, false", "true, true, false", "false, false, true")
    fun `a chapter whose name alone is kept is not partly translated`(
        apart: Boolean,
        bought: Boolean,
        failed: Boolean,
    ) =
        runTest {
            preferences.translateChapterNames().set(apart)
            val app = App(this)
            if (bought) app.fromList(chapterOf(StoredType.NOVELS))
            first.blanks = if (failed) setOf("가", "나") else emptySet()

            val shown = app.read(consent = if (failed) agreed() else Consent.KeptOnly)

            (shown.isPartly to shown.answeredBy) shouldBe (false to null)
        }

    // What every build so far kept answers under: a change here would have them paid for again
    @ParameterizedTest(name = "{0}, names apart {1}, a term and a chapter carried in {2}")
    @MethodSource("keys")
    fun `a chapter's own requests keep the keys they had`(
        type: StoredType,
        apart: Boolean,
        extra: Boolean,
        keys: List<String>,
    ) = runTest {
        preferences.translateChapterNames().set(apart)
        if (extra) {
            change(Since.GLOSSARY_TERM, type)
            settings.stored(type)[1L] =
                EntryTranslationSettings(chapterKeyedAs = mapOf(chapterOf(type).chapterUrl to "/was"))
        }

        App(this).withChapter(type)

        rows.rows.keys shouldBe keys.toSet()
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(StoredType::class)
    fun `Translate again asks for the name anew, over the one the list bought`(type: StoredType) = runTest {
        val app = App(this)
        app.fromList(chapterOf(type))
        app.storage.renew(listOf(chapterOf(type)), "en") {}

        App(this).withChapter(type)

        timesSent shouldBe 2
    }

    @ParameterizedTest(name = "{0}, cache gone {1}")
    @CsvSource("MANGA, false", "MANGA, true", "NOVELS, false", "NOVELS, true")
    fun `the list shows the name Translate again paid for, not the one it bought before`(
        type: StoredType,
        cacheGone: Boolean,
    ) = runTest {
        val app = App(this)
        app.fromList(chapterOf(type))
        app.storage.renew(listOf(chapterOf(type)), "en") {}
        first.version = "2"
        app.withChapter(type)
        timesSent shouldBe 2
        if (cacheGone) rows.clear()

        App(this).kept(chapterOf(type)) shouldBe mapOf(10L to "First2 $NAME")
    }

    // Its old name was bought by a clock running ahead, which the names file alone may still tell
    @ParameterizedTest(name = "{0}, cache gone {1}")
    @CsvSource("MANGA, false", "MANGA, true", "NOVELS, false", "NOVELS, true")
    fun `a clock set back neither shows the old name after Translate again nor buys the new one twice`(
        type: StoredType,
        cacheGone: Boolean,
    ) = runTest {
        wall = 9
        App(this).fromList(chapterOf(type))
        if (cacheGone) rows.clear()
        wall = 5
        App(this).storage.renew(listOf(chapterOf(type)), "en") {}
        val shown = App(this).kept(chapterOf(type))
        first.version = "2"
        wall = 2
        App(this).withChapter(type)
        App(this).withChapter(type)

        (shown to App(this).kept(chapterOf(type))) shouldBe (emptyMap<Long, String>() to mapOf(10L to "First2 $NAME"))
        timesSent shouldBe 2
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(StoredType::class)
    fun `opening the list after Translate again leaves the name to be asked anew`(type: StoredType) = runTest {
        val app = App(this)
        app.withChapter(type)
        app.storage.renew(listOf(chapterOf(type)), "en") {}
        app.kept(chapterOf(type))

        app.withChapter(type)

        timesSent shouldBe 2
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = ["clear", "delete series", "delete the last 20", "again for the last 20"])
    fun `nothing is paid for after its translations were ended`(verb: String) = runTest {
        val chapters = many(60)
        val app = App(this)
        val asked = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        first.gate = gate
        first.onRequest = { asked.complete(Unit) }
        val list = async { app.fromList(*chapters) }
        asked.await()
        when (verb) {
            "clear" -> app.storage.clear()
            "delete series" -> app.storage.forget(chapters.toList()) {}
            "again for the last 20" -> app.storage.renew(chapters.drop(40), "en") {}
            else -> app.storage.forget(chapters.drop(40)) {}
        }
        gate.complete(Unit)
        val _ = list.await()

        val sent = first.requests.flatten().size
        sent shouldBe if (verb == "clear" || verb == "delete series") 20 else 40
    }

    @ParameterizedTest(name = "cut short {0}, cache gone {1}")
    @CsvSource("true, false, 60, 60", "true, true, 40, 80", "false, true, 40, 80")
    fun `a broken names file costs no more than its own names`(cut: Boolean, evicted: Boolean, seen: Int, sent: Int) =
        runTest {
            val chapters = many(60)
            App(this).fromList(*chapters)
            if (evicted) rows.clear()
            val file = root.walk().first { it.name.startsWith("names.en.") }
            if (cut) file.writeText(file.readText().dropLast(1)) else check(file.delete() && file.mkdirs())

            App(this).kept(*chapters).size shouldBe seen
            App(this).fromList(*chapters)

            first.requests.flatten().size shouldBe sent
        }

    @Test
    fun `one chapter's unreadable units file hides no other chapter's name, and its own is not paid for`() = runTest {
        val chapters = many(40)
        val unasked = SERIES.chapter(999, "제999화", "/c/999")
        val app = App(this)
        app.fromList(*chapters)
        app.folder.write(unasked, "en", mapOf("a" to "A")) shouldBe true
        val units = root.walk().first { it.isFile && it.name.endsWith(".en.json") && !it.name.startsWith("names") }
        units.delete()
        units.mkdirs()

        val found = App(this).fromList(*chapters, unasked)

        (found.look.names.size to first.requests.flatten().size) shouldBe (40 to 40)
        withClue("a name bought may be in there, so none is written over it") {
            App(this).name(unasked) shouldBe null
        }
    }

    @Test
    fun `a name whose chapter moves while asked for is found where it landed`() = runTest {
        val local = TranslatedSeries.local(StoredType.MANGA, 1, "/m")
        val from = local.chapter(10, NAME, "/c/1")
        val to = local.chapter(10, NAME, "/c/9")
        val moved = MovedChapter(1, "/m", "/c/1", 1, "/m", "/c/9")
        pending = Carries(mutableListOf(PendingCarry(1, StoredType.MANGA, moved)))
        val app = App(this)
        val asked = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        first.gate = gate
        first.onRequest = { asked.complete(Unit) }
        val list = async { app.fromList(from) }
        asked.await()
        val _ = app.storage.carry(StoredType.MANGA, listOf(moved)) {}
        gate.complete(Unit)
        val _ = list.await()

        App(this).kept(to).size shouldBe 1
    }

    @ParameterizedTest(name = "names apart {0}")
    @ValueSource(booleans = [false, true])
    fun `a heading that equals the name bought from the list is not sent with the text`(apart: Boolean) = runTest {
        preferences.translateChapterNames().set(apart)
        val app = App(this)
        app.fromList(chapterOf(StoredType.NOVELS))

        val shown = app.read(HEADED)

        first.requests shouldBe listOf(listOf(NAME), listOf("가"))
        shown.content.text shouldContain "First $NAME"
    }

    // Beside the text a model may leave a title as it was, which the setting is there to mend
    @ParameterizedTest(name = "then apart {0}")
    @CsvSource("false, 1", "true, 2")
    fun `a name left as it was beside the text is asked again only by itself`(apart: Boolean, times: Int) = runTest {
        first.asItWas = setOf("OVA II")
        val _ = App(this).read(name = "OVA II")
        preferences.translateChapterNames().set(apart)

        repeat(2) { App(this).read(name = "OVA II") }

        first.requests.flatten().count { it == "OVA II" } shouldBe times
    }

    // As every build so far left them: the name in the chapter's own file, and in the record of chapters whole
    @ParameterizedTest(name = "{0}, names apart {1}")
    @CsvSource("MANGA, false", "MANGA, true", "NOVELS, false", "NOVELS, true")
    fun `a name kept before the names files were is shown and not asked again`(type: StoredType, apart: Boolean) =
        runTest {
            preferences.translateChapterNames().set(apart)
            val app = App(this)
            val spec = app.names.specs(listOf(chapterOf(type)), "ko", "en")!!.single()
            app.folder.write(spec.chapter, "en", mapOf(ChapterTranslator.unitKey(spec, NAME) to "Old")) shouldBe true
            val unmarked = App(this).fromList(spec.chapter).look.names
            app.folder.finish(spec.chapter, "en", "Old") shouldBe true
            rows.clear()

            App(this).kept(spec.chapter) shouldBe mapOf(10L to "Old")
            App(this).withChapter(type)
            unmarked shouldBe mapOf(10L to "Old")
            timesSent shouldBe 0
        }

    // Kept by a build that filed it by no term, so it may be the spelling the user corrected
    @Test
    fun `a name recorded with its chapter before is asked anew once a user's term is in it`() = runTest {
        App(this).folder.finish(MANGA, "en", "Old") shouldBe true
        glossary.put(StoredType.MANGA, 1L, GlossaryTerm("서윤", "Seo-yun"))

        App(this).list.look(listOf(MANGA), "en") shouldBe ChapterListNames.Look(missing = 1, requests = 1)
    }

    @Test
    fun `a bought name stays when the list is later identified as the reader's language`() = runTest {
        sourceLanguage = "all"
        identifiedAs = "ko"
        App(this).fromList(MANGA)
        identifiedAs = "en"

        App(this).kept(MANGA) shouldBe mapOf(10L to "First $NAME")
    }

    @ParameterizedTest(name = "names apart {0}")
    @ValueSource(booleans = [false, true])
    fun `a name the list bought after Translate again is the one shown once its chapter is done`(apart: Boolean) =
        runTest {
            preferences.translateChapterNames().set(apart)
            val app = App(this)
            val _ = app.read()
            app.storage.renew(listOf(chapterOf(StoredType.NOVELS)), "en") {}
            first.version = "2"
            app.fromList(chapterOf(StoredType.NOVELS))
            val whole = app.read()
            val again = App(this).read(consent = Consent.KeptOnly)
            rows.clear()
            val cold = App(this).read(consent = Consent.KeptOnly)

            listOf(whole, again, cold).map { it.title } shouldBe List(3) { "First2 $NAME" }
        }

    @Test
    fun `one names file that will not open is told of and keeps no other name from being asked`() = runTest {
        App(this).fromList(*many(20))
        val file = namesFile()
        check(file.delete() && file.mkdirs())
        val new = SERIES.chapter(999, "제999화 새", "/c/999")

        val found = App(this).fromList(new)
        val _ = App(this).name(new)

        found.look.unread shouldBe setOf(999L)
        first.requests.flatten().count { it == "제999화 새" } shouldBe 1
    }

    @Test
    fun `a names file read half synced is found once whole`() = runTest {
        val chapters = many(20)
        App(this).fromList(*chapters)
        rows.clear()
        val whole = namesFile().readText()
        namesFile().writeText(whole.take(200))
        val app = App(this)
        val _ = app.kept(*chapters)
        namesFile().writeText(whole)

        val seen = app.kept(*chapters).size
        app.fromList(*chapters)

        (seen to first.requests.flatten().size) shouldBe (20 to 20)
    }

    @Test
    fun `a chapter its source renamed does not keep the old name in the list`() = runTest {
        val _ = App(this).read()
        val renamed = translatedChapter(NOVEL, NOVEL_ROW.copy(name = "제2장 귀환"))

        App(this).kept(renamed) shouldBe emptyMap()
    }

    // By script and language, for the list and the chapter alike; none identified is asked
    @ParameterizedTest(name = "{0} from {1} identified {2} into {3}")
    @CsvSource(
        "Side Story, ko, en, de, 1",
        "Side Story, ko, en, en, 0",
        "Side Story, ko,, en, 1",
        "제1장 서윤, ko, en, en, 1",
        "Side Story 外伝, ko, en, en, 1",
        "第1章 再会, ja, zh, zh, 1",
        "101, ko, en, de, 0",
        "Episode 5, ko, de, en, 0",
        "Episode 5, ko, en, de, 1",
    )
    fun `a name is left alone only where it is in the reading language`(
        name: String,
        from: String,
        identified: String?,
        to: String,
        times: Int,
    ) = runTest {
        sourceLanguage = from
        identifiedAs = identified
        val app = App(this)

        app.fromList(SERIES.chapter(10, name, "/c/1"), to = to)
        val byList = first.requests.size
        val _ = app.name(TranslatedSeries.manga(2, 7, "/other").chapter(11, name, "/c/1"), to, from = from)

        (byList to first.requests.size) shouldBe (times to 2 * times)
    }

    @Test
    fun `a series of no language that can be told is named to the caller`() = runTest {
        sourceLanguage = "all"

        val ended = App(this).fromList(MANGA)

        (ended.look.unknown to ended.end) shouldBe (setOf(MANGA.series) to ChapterListNames.End.Done)
    }

    @ParameterizedTest(name = "asked by the list {0}")
    @ValueSource(booleans = [true, false])
    fun `names another device bought while the app is open are not bought again`(list: Boolean) = runTest {
        val app = App(this)
        app.fromList(SERIES.chapter(500, "제500화 옛", "/c/500"))
        App(this).fromList(MANGA)
        rows.clear()

        if (list) app.fromList(MANGA) else app.name(MANGA)

        timesSent shouldBe 1
    }

    @Test
    fun `a refused name is asked once under the list's tap, and once more by its chapter's own`() = runTest {
        first.listed = { sent -> sent.map { null } }
        val app = App(this)
        val consent = agreed()
        repeat(3) { app.fromList(chapterOf(StoredType.NOVELS), consent = consent) }
        val asked = timesSent

        val read = app.read()

        (asked to timesSent) shouldBe (1 to 2)
        read.title shouldBe "First $NAME"
    }

    @ParameterizedTest(name = "asked by the list {0}")
    @ValueSource(booleans = [true, false])
    fun `a name bought after its entry stopped counting shows and is filed, over an older one in the chapter's file`(
        list: Boolean,
    ) = runTest {
        sourceLanguage = "es"
        preferences.translateChapterNames().set(true)
        val chapter = translatedChapter(NOVEL, novelRow(21, "Madrid"))
        val app = App(this)
        val spec = app.names.specs(listOf(chapter), "es", "en")!!.single()
        app.folder.write(chapter, "en", mapOf(ChapterTranslator.unitKey(spec, "Madrid") to "Old")) shouldBe true
        val asked = ChapterNameTranslation.askedOf("Madrid", emptyList())
        val asItWas = NameAnswer(asked, "Madrid", "x", at = 9, apart = false)
        app.folder.writeNames(mapOf(chapter to listOf(asItWas)), "en") shouldBe true
        // Killed before the folder took the one it paid for
        App(this).run {
            files.refuses = true
            fromList(chapter)
        }

        val next = App(this)
        if (list) next.fromList(chapter) else next.name(chapter, from = "es")

        App(this).kept(chapter) shouldBe mapOf(21L to "First Madrid")
        first.requests.size shouldBe 1
    }

    // One still syncing reads as short too; -1 stands for an age the provider does not tell
    @ParameterizedTest(name = "changed {0} hours ago: {2}")
    @CsvSource("25, true, unreadable", "23, false, json", "-1, false, json", "0, false, json")
    fun `a delete puts a names file corrupt for a day aside, so no later one is held up by it`(
        hours: Long,
        isGone: Boolean,
        left: String,
    ) = runTest {
        App(this).fromList(MANGA)
        namesFile().writeText(namesFile().readText().take(40))
        val at = mapOf(-1L to 0L)[hours] ?: (System.currentTimeMillis() - hours * 60 * 60 * 1000)
        namesFile().setLastModified(at) shouldBe true

        App(this).storage.forget(listOf(MANGA)) {} shouldBe isGone
        root.walk().filter { it.name.startsWith("names.") }.map { it.name.substringAfterLast('.') }.toList() shouldBe
            listOf(left)
    }

    @Test
    fun `a look leaves a half synced names file where it is`() = runTest {
        App(this).fromList(MANGA)
        namesFile().writeText(namesFile().readText().take(40))
        rows.clear()

        App(this).list.look(listOf(MANGA), "en").unread shouldBe setOf(10L)
        namesFile().name.endsWith(".json") shouldBe true
    }

    // The database lets an answer go, so a refused name is held until the folder takes it
    @ParameterizedTest(name = "{0}")
    @EnumSource(StoredType::class)
    fun `a name the folder refuses goes in with the next write for its chapter`(type: StoredType) = runTest {
        val app = App(this)
        app.files.refuses = true
        app.fromList(chapterOf(type))
        rows.clear()
        val shown = app.kept(chapterOf(type))
        app.files.refuses = false
        app.fromList(chapterOf(type))

        shown shouldBe mapOf(10L to "First $NAME")
        App(this).kept(chapterOf(type)) shouldBe shown
        timesSent shouldBe 1
    }

    @Test
    fun `a chapter is not recorded whole while the folder refuses its name`() = runTest {
        val app = App(this)
        app.files.refuses = true
        val _ = app.read()
        val before = app.storage.finished(listOf(chapterOf(StoredType.NOVELS)), "en")
        app.files.refuses = false
        val _ = app.read()

        before shouldBe emptyMap()
        app.storage.finished(listOf(chapterOf(StoredType.NOVELS)), "en") shouldBe mapOf(10L to "First $NAME")
        timesSent shouldBe 1
    }

    @Test
    fun `a full phone ends the tap, the names it was answered kept in the folder`() = runTest {
        rows.full = true
        val consent = agreed()

        val ended = App(this).fromList(*many(40), consent = consent)

        ended.end shouldBe ChapterListNames.End.Failed(TranslationResult.ErrorCode.STORAGE_FAILED)
        first.requests.size shouldBe 1
        App(this).kept(*many(40)).size shouldBe 20
    }

    // Its address keeps another chapter's files until the carry waiting to take them away
    @Test
    fun `a name of a chapter whose address another is still leaving is not filed there until it has left`() = runTest {
        val local = TranslatedSeries.local(StoredType.MANGA, 1, "/m")
        val moved = MovedChapter(2, "/m", "/c/1", 2, "/m", "/c/9")
        val carries = mutableListOf(PendingCarry(1, StoredType.MANGA, moved))
        pending = Carries(carries)
        val chapter = local.chapter(10, NAME, "/c/1")
        val app = App(this)
        app.fromList(chapter)
        val early = root.walk().count { it.name.startsWith("names.") }
        carries.clear()
        app.fromList(chapter)
        rows.clear()

        early shouldBe 0
        App(this).kept(chapter) shouldBe mapOf(10L to "First $NAME")
        timesSent shouldBe 1
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource("stop, 20", "nothing, 60")
    fun `the page left ends the list before its next request, the one out kept`(verb: String, sent: Int) = runTest {
        val chapters = many(60)
        val app = App(this)
        val asked = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        first.gate = gate
        first.onRequest = { asked.complete(Unit) }
        val run = app.list.start(chapters.toList(), agreed(), chapters.size, "en")
        asked.await()
        if (verb == "stop") run.stop()
        gate.complete(Unit)
        val ended = run.progress.first { it.end != null }

        (first.requests.flatten().size to ended.look.names.size) shouldBe (sent to sent)
        (ended.done to ended.total) shouldBe (sent to 60)
    }

    @ParameterizedTest(name = "{0}, the engine charges {1}")
    @CsvSource("kept only, true", "kept only, false", "no tap, true")
    fun `an engine is asked nothing by who may not ask it`(consent: String, charges: Boolean) = runTest {
        first.chargesPerUse = charges
        val ended = App(this).fromList(MANGA, consent = if (consent == "kept only") Consent.KeptOnly else Consent.FREE)

        (ended.end to first.requests.size) shouldBe (ChapterListNames.End.NotAgreed to 0)
    }

    @Test
    fun `a merged list tells of each series what a tap would ask`() = runTest {
        val other = TranslatedSeries.manga(2, 7, "/other")
        val app = App(this)
        app.fromList(MANGA)

        val look = app.list.look(
            listOf(
                MANGA,
                SERIES.chapter(11, "제2장 서윤", "/c/2"),
                SERIES.chapter(12, "제2장 서윤", "/c/3"),
                other.chapter(20, NAME, "/o/1"),
                other.chapter(21, "101", "/o/2"),
            ),
            "en",
        )

        look shouldBe ChapterListNames.Look(
            names = mapOf(10L to "First $NAME"),
            missing = 2,
            requests = 2,
            engines = setOf("First"),
        )
    }

    @ParameterizedTest(name = "{0} chapters")
    @ValueSource(ints = [10, 400])
    fun `a look reads the cache in one go however long the list`(count: Int) = runTest {
        val app = App(this)
        rows.reads = 0

        val look = app.list.look(many(count).toList(), "en")

        (look.missing to rows.reads) shouldBe (count to 1)
    }

    // Each chapter translated by itself files its one name
    @Test
    fun `names bought a chapter at a time are kept in few files, all found`() = runTest {
        val chapters = many(65)
        val app = App(this)
        chapters.forEach { val _ = app.name(it) }
        rows.clear()

        val files = root.walk().count { it.name.startsWith("names.en.") }

        (files < 25) shouldBe true
        App(this).kept(*chapters).size shouldBe 65
    }

    @Test
    fun `names that are only a number are written by a tap, and only the others are sent`() = runTest {
        val app = App(this)
        val chapters =
            arrayOf(SERIES.chapter(1, "1화", "/c/1"), SERIES.chapter(2, NAME, "/c/2"), SERIES.chapter(3, "3화", "/c/3"))
        val before = app.list.look(chapters.toList(), "en")

        val ran = app.fromList(*chapters, limit = before.missing)

        (before.missing to before.requests) shouldBe (3 to 1)
        before.names shouldBe emptyMap()
        first.requests shouldBe listOf(listOf(NAME))
        (ran.done to ran.total) shouldBe (3 to 3)
        ran.look.names shouldBe mapOf(1L to "Episode 1", 2L to "First $NAME", 3L to "Episode 3")
        App(this).kept(*chapters) shouldBe ran.look.names
    }

    @ParameterizedTest(name = "written by the list {0}")
    @ValueSource(booleans = [true, false])
    fun `a chapter its source names again after its number was written is asked for by its new name`(list: Boolean) =
        runTest {
            val app = App(this)
            val chapter = SERIES.chapter(2, "2화", "/c/2")
            if (list) app.fromList(chapter) else app.folder.finish(chapter, "en", app.name(chapter)) shouldBe true

            val after = App(this).list.look(listOf(SERIES.chapter(2, "2화 서윤", "/c/2")), "en")

            (after.names to after.missing) shouldBe (emptyMap<Long, String>() to 1)
        }

    @ParameterizedTest(name = "written by the list {0}")
    @ValueSource(booleans = [true, false])
    fun `no number is written while a names file that may hold a bought name cannot be read`(list: Boolean) = runTest {
        val chapter = SERIES.chapter(2, "2화", "/c/2")
        App(this).fromList(MANGA)
        val names = root.walk().first { it.isFile && it.name.startsWith("names") }
        names.writeText(names.readText().dropLast(9))

        val app = App(this)
        val before = app.list.look(listOf(chapter), "en")
        val written = if (list) app.fromList(chapter).look.names[2L] else app.name(chapter)

        written shouldBe null
        (before.missing to before.unread) shouldBe (0 to setOf(2L))
    }

    @ParameterizedTest(name = "written by the list {0}")
    @ValueSource(booleans = [true, false])
    fun `a name bought elsewhere after Translate again wins over a number written before its file came`(
        list: Boolean,
    ) = runTest {
        val chapter = SERIES.chapter(2, "2화", "/c/2")
        val app = App(this)
        val _ = app.name(chapter)
        app.storage.renew(listOf(chapter), "en") {}
        val bought = rows.newestRenewal() + 1
        val written = if (list) app.fromList(chapter).look.names[2L] else app.name(chapter)

        App(this).kept(chapter) shouldBe mapOf(2L to "Episode 2")

        val asked = ChapterNameTranslation.askedOf("2화", emptyList())
        val other = NameAnswer(asked, "The Second", "x", bought, apart = true)
        app.folder.writeNames(mapOf(chapter to listOf(other)), "en") shouldBe true

        written shouldBe "Episode 2"
        App(this).kept(chapter) shouldBe mapOf(2L to "The Second")
    }

    @Test
    fun `a yes to numbered names alone buys no name that came meanwhile`() = runTest {
        val app = App(this)

        val _ = app.fromList(SERIES.chapter(1, "1화", "/c/1"), SERIES.chapter(2, NAME, "/c/2"), limit = 1)

        first.requests shouldBe emptyList()
    }

    @Test
    fun `a chapter opened with only a number for its name pays nothing for it, unless the user named it`() = runTest {
        val chapter = SERIES.chapter(2, "2화", "/c/2")

        val written = App(this).name(chapter)
        glossary.put(StoredType.MANGA, 1L, GlossaryTerm("2화", "The second"))
        val named = App(this).name(chapter)

        written shouldBe "Episode 2"
        named shouldNotBe "Episode 2"
        first.requests.size shouldBe 1
    }

    private fun novelRow(id: Long, name: String = NAME) = NOVEL_ROW.copy(id = id, url = "/c$id", name = name)

    @ParameterizedTest(name = "read with the name as its heading {0}")
    @ValueSource(booleans = [true, false])
    fun `deleting one chapter leaves another of its name whole and unpaid`(headed: Boolean) = runTest {
        val app = App(this)
        val text = if (headed) HEADED else TEXT
        val a = novelRow(21)
        val b = novelRow(22)
        val _ = app.readRow(a, text)
        val whole = app.readRow(b, text)
        app.storage.forget(listOf(translatedChapter(NOVEL, a))) {} shouldBe true

        val app2 = App(this)
        val after = app2.readRow(b, text, Consent.KeptOnly)
        val sentBefore = first.requests.flatten().toList()
        val _ = app2.readRow(b, text)

        (after.isPartly to after.title) shouldBe (whole.isPartly to whole.title)
        first.requests.flatten().size shouldBe sentBefore.size
    }

    @Test
    fun `one chapter's echo does not take the name another was bought`() = runTest {
        val a = translatedChapter(NOVEL, novelRow(21))
        val app = App(this)
        app.fromList(a)
        app.storage.renew(listOf(translatedChapter(NOVEL, novelRow(22))), "en") {}
        first.asItWas = setOf(NAME)
        val _ = app.readRow(novelRow(22), TEXT)
        rows.clear()
        val look = App(this).list.look(listOf(a), "en")

        look.names shouldBe mapOf(21L to "First $NAME")
    }

    @Test
    fun `a deleted chapter opened again does not take back the name another still has`() = runTest {
        val app = App(this)
        val (a, b) = listOf(novelRow(21), novelRow(22))
        val _ = app.readRow(a, TEXT)
        val _ = app.readRow(b, TEXT)
        app.storage.forget(listOf(translatedChapter(NOVEL, a))) {} shouldBe true
        val _ = app.readRow(a, TEXT, Consent.KeptOnly)
        app.storage.forget(listOf(translatedChapter(NOVEL, b))) {} shouldBe true

        App(this).kept(translatedChapter(NOVEL, a)) shouldBe emptyMap()
    }

    @Test
    fun `two chapters of one name are gone once both are deleted, whatever looks between`() = runTest {
        val app = App(this)
        val other = MANGA.copy(chapterId = 11, chapterUrl = "/c/11")
        app.fromList(MANGA, other)
        app.storage.forget(listOf(MANGA)) {} shouldBe true
        val _ = app.kept(MANGA, other)
        app.storage.forget(listOf(other)) {} shouldBe true

        App(this).kept(MANGA, other) shouldBe emptyMap()
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = ["other engine picked", "translation off", "reading language", "own source language"])
    fun `a list stops paying once settings change`(what: String) = runTest {
        val chapters = many(60)
        val app = App(this)
        val payees = Payees(Spending.payee(first))
        first.onRequest = {
            when (what) {
                "other engine picked" -> engine = second
                "translation off" -> preferences.enabled().set(false)
                "reading language" -> preferences.targetLanguage().set("es")
                else -> preferences.sourceLanguage().set("ja")
            }
        }
        val _ = app.fromList(*chapters, consent = Consent.Agreed(Tap()) { payees })

        first.requests.flatten().size shouldBe 20
    }

    @Test
    fun `a term edited mid list is not bought under its old spelling`() = runTest {
        val chapters = many(60)
        val app = App(this)
        val asked = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        first.gate = gate
        first.onRequest = { asked.complete(Unit) }
        val list = async { app.fromList(*chapters) }
        asked.await()
        glossary.put(StoredType.MANGA, 1L, GlossaryTerm("이름", "Naem"))
        gate.complete(Unit)
        val _ = list.await()
        val _ = app.fromList(*chapters)

        // Only the first request was out when the term came
        first.requests.flatten().size shouldBe 80
    }

    @Test
    fun `a list whose every answer is under a translated name stops paying`() = runTest {
        first.listed = { sent -> sent.map { null } }
        val ended = App(this).fromList(*many(200))

        (first.requests.size to ended.end) shouldBe (1 to ChapterListNames.End.NoneAnswered)
    }

    @Test
    fun `an engine that charges and takes few names at once is stopped within a chunk`() = runTest {
        first.batchCount = 5
        first.listed = { sent -> sent.map { null } }
        val ended = App(this).fromList(*many(20))

        (first.requests.size to ended.end) shouldBe (1 to ChapterListNames.End.NoneAnswered)
    }

    // A free engine is asked once more for those, and what it says then ends nothing either
    @ParameterizedTest(name = "{0} of every 20 names refused")
    @CsvSource("2, 6, DONE", "20, 2, NONE")
    fun `a free engine that refuses some names is asked for the rest of the list`(
        refused: Int,
        sent: Int,
        end: String,
    ) = runTest {
        first.chargesPerUse = false
        val useless = many(60).toList().chunked(20).flatMap { it.take(refused) }.map { it.nameLine }.toSet()
        first.listed = { names -> names.map { if (it in useless) it else "First $it" } }
        val ended = App(this).fromList(*many(60))

        val ends = mapOf("DONE" to ChapterListNames.End.Done, "NONE" to ChapterListNames.End.NoneAnswered)
        (first.requests.size to ended.end) shouldBe (sent to ends[end])
    }

    // Each its own series, so a request holds one name
    @ParameterizedTest(name = "{0} answered under a name of its own")
    @CsvSource("1, 3, DONE", "2, 2, NONE")
    fun `one name spelled its own way ends no list, two in a row do`(lost: Int, sent: Int, end: String) = runTest {
        var asked = 0
        first.listed = { names -> names.map { it.takeIf { ++asked > lost }?.let { name -> "First $name" } } }
        val chapters = (1L..3L).map { TranslatedSeries.manga(it * 10, 7, "/s$it").chapter(it, "제${it}장 서윤", "/$it") }
        val ended = App(this).fromList(*chapters.toTypedArray())

        val ends = mapOf("DONE" to ChapterListNames.End.Done, "NONE" to ChapterListNames.End.NoneAnswered)
        (first.requests.size to ended.end) shouldBe (sent to ends[end])
    }

    @Test
    fun `a tap asks no more names than it was agreed to`() = runTest {
        val ended = App(this).fromList(*many(60), limit = 30)

        (first.requests.flatten().size to ended.total) shouldBe (30 to 30)
    }

    // Short answers, so one read whole says nothing of the chapters the same tap's engine cuts off
    @Test
    fun `a list answered whole does not start the tap's count of cut answers over`() = runTest {
        val tap = Tap()
        val payees = Payees(Spending.payee(first))
        tap.cutOff(first)
        App(this).fromList(MANGA, consent = Consent.Agreed(tap) { payees })
        tap.cutOff(first)

        (tap.refusal(first) != null) shouldBe true
    }

    @Test
    fun `a request reads the names files once, not once a name`() = runTest {
        val small = App(this)
        small.fromList(*many(2))
        rows.clear()
        val large = App(this, at = File(root, "other").apply { mkdirs() })
        large.fromList(*many(20))

        (large.files.reads to first.requests.flatten().size) shouldBe (small.files.reads to 22)
    }

    @Test
    fun `one series no engine can translate leaves the others asked`() = runTest {
        first.unready = setOf("ja")
        val ja = TranslatedSeries.manga(3, 8, "/ja").chapter(30, "第1話 再会", "/j/1")
        val app = App(this)
        val ended = app.fromList(ja, MANGA)

        (ended.total to ended.look.names) shouldBe (1 to mapOf(10L to "First $NAME"))
        ended.look.unready.keys shouldBe setOf(ja.series)
    }

    @Test
    fun `a look counts no name the engine cannot translate at all, and fetches nothing`() = runTest {
        first.unsupported = setOf("ko")
        val look = App(this).list.look(listOf(MANGA), "en")

        (look.missing to look.unready.keys) shouldBe (0 to setOf(MANGA.series))
    }

    @ParameterizedTest(name = "{0} answered {1}")
    @CsvSource("第１話 再会, 第1話 再会", "第1話 再会, 第1話「再会」", "再会, 再会。")
    fun `an answer still the original is not kept as a translation`(name: String, answer: String) = runTest {
        sourceLanguage = "ja"
        first.listed = { listOf(answer) }
        val chapter = SERIES.chapter(10, name, "/c/1")
        App(this).fromList(chapter).look.names shouldBe emptyMap()
        App(this).list.look(listOf(chapter), "en").missing shouldBe 1
    }

    @Test
    fun `a name right as it is but for its punctuation is asked once`() = runTest {
        sourceLanguage = "es"
        first.listed = { listOf("Madrid!") }
        val chapter = SERIES.chapter(10, "Madrid", "/c/1")
        App(this).fromList(chapter).look.names shouldBe emptyMap()

        App(this).list.look(listOf(chapter), "en") shouldBe ChapterListNames.Look()
    }

    @Test
    fun `a mixed list read as English still asks for its Korean names, and those alone`() = runTest {
        sourceLanguage = "all"
        identifiedAs = "en"
        val chapters = listOf(SERIES.chapter(1, "Chapter 1 The Beginning", "/1"), SERIES.chapter(2, NAME, "/2"))
        App(this).list.look(chapters, "en").missing shouldBe 1
        App(this).fromList(*chapters.toTypedArray())

        first.requests.flatten() shouldBe listOf(NAME)
    }

    @Test
    fun `a name found in its chapter's own file is not counted again after a tap`() = runTest {
        val app = App(this)
        val spec = app.names.specs(listOf(MANGA), "ko", "en")!!.single()
        app.folder.write(MANGA, "en", mapOf(ChapterTranslator.unitKey(spec, NAME) to "Old")) shouldBe true
        preferences.translateChapterNames().set(true)
        App(this).fromList(MANGA).look.names shouldBe mapOf(10L to "Old")

        App(this).list.look(listOf(MANGA), "en") shouldBe ChapterListNames.Look(names = mapOf(10L to "Old"))
    }

    @Test
    fun `a list opened while the chapter asks pays for the name once`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val out = CompletableDeferred<Unit>()
        first.gate = gate
        first.onRequest = { out.complete(Unit) }
        val app = App(this)
        val chapter = async { app.read() }
        out.await()
        val list = async { app.fromList(chapterOf(StoredType.NOVELS)) }
        gate.complete(Unit)
        val _ = chapter.await()

        (list.await().look.names to timesSent) shouldBe (mapOf(10L to "First $NAME") to 1)
    }

    @Test
    fun `a renewed chapter is not given its twin's old name as new`() = runTest {
        val app = App(this)
        val twin = SERIES.chapter(11, NAME, "/c/11")
        val spec = app.names.specs(listOf(MANGA), "ko", "en")!!.single()
        app.folder.write(MANGA, "en", mapOf(ChapterTranslator.unitKey(spec, NAME) to "Old")) shouldBe true
        app.storage.renew(listOf(twin), "en") {}
        App(this).fromList(MANGA, twin)

        // Asked anew, and once, so no later tap finds it missing
        App(this).kept(MANGA, twin) shouldBe mapOf(10L to "First $NAME", 11L to "First $NAME")
        App(this).fromList(MANGA, twin)
        timesSent shouldBe 1
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = ["echo", "blank", "an echo and nothing else"])
    fun `a list whose answers are of no use stops paying`(kind: String) = runTest {
        first.listed = { sent ->
            when (kind) {
                "echo" -> sent
                "blank" -> sent.map { "" }
                else -> listOf(sent.first()) + sent.drop(1).map { null }
            }
        }
        val ended = App(this).fromList(*many(200))

        (first.requests.size to ended.end) shouldBe (1 to ChapterListNames.End.NoneAnswered)
    }

    @Test
    fun `a look after a restart does not bring back a name both its chapters are deleted of`() = runTest {
        val app = App(this)
        val other = MANGA.copy(chapterId = 11, chapterUrl = "/c/11")
        app.fromList(MANGA, other)
        app.storage.forget(listOf(MANGA)) {} shouldBe true
        val again = App(this)
        val _ = again.kept(MANGA, other)
        again.storage.forget(listOf(other)) {} shouldBe true
        App(this).kept(MANGA, other) shouldBe emptyMap()
    }

    // Its answer out when the list is stopped, or its settings change
    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = ["stopped", "reading language"])
    fun `a list ended while its useless request is out ends as stopped`(what: String) = runTest {
        val app = App(this)
        first.listed = { sent -> sent.map { null } }
        val asked = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        first.gate = gate
        first.onRequest = { asked.complete(Unit) }
        val run = app.list.start(many(20).toList(), agreed(), 20, "en")
        asked.await()
        when (what) {
            "stopped" -> run.stop()
            else -> preferences.targetLanguage().set("es")
        }
        gate.complete(Unit)

        run.progress.first { it.end != null }.end shouldBe ChapterListNames.End.Stopped
    }

    // Its own newer answer, but beside the text, which a name asked by itself is there to mend
    @ParameterizedTest(name = "from the list {0}")
    @ValueSource(booleans = [true, false])
    fun `a name rightly left as it was is asked by itself, not shown as before Translate again`(listed: Boolean) =
        runTest {
            val ch = leftAsItWas()
            preferences.translateChapterNames().set(true)
            val again = App(this)
            val shown = if (listed) again.fromList(ch).look.names else mapOf(21L to again.name(ch, from = "es"))

            (first.requests.flatten() to shown) shouldBe (listOf("Madrid") to mapOf(21L to "First Madrid"))
            App(this).kept(ch) shouldBe shown
        }

    // Bought by itself, then answered as it is beside the text after Translate again
    private suspend fun TestScope.leftAsItWas(): TranslatedChapter {
        sourceLanguage = "es"
        val app = App(this)
        val row = novelRow(21, "Madrid")
        val chapter = translatedChapter(NOVEL, row)
        preferences.translateChapterNames().set(true)
        app.fromList(chapter)
        preferences.translateChapterNames().set(false)
        val _ = app.readRow(row, TEXT)
        app.storage.renew(listOf(chapter), "en") {}
        first.asItWas = setOf("Madrid")
        val _ = app.readRow(row, TEXT)
        first.requests.clear()
        return chapter
    }

    // Paid for, it stays until an answer that counts replaces it
    @ParameterizedTest(name = "asked by itself {0}")
    @ValueSource(booleans = [true, false])
    fun `a name no engine answers after Translate again keeps its old one, and is not asked for again`(apart: Boolean) =
        runTest {
            val app = App(this)
            val row = novelRow(21)
            val chapter = translatedChapter(NOVEL, row)
            preferences.translateChapterNames().set(apart)
            app.fromList(chapter)
            val _ = app.readRow(row, TEXT)
            app.storage.renew(listOf(chapter), "en") {}
            first.asItWas = setOf(NAME)
            first.blanks = setOf(NAME)
            first.requests.clear()
            val _ = app.readRow(row, TEXT)
            timesSent shouldBe 1
            first.requests.clear()

            App(this).list.look(listOf(chapter), "en") shouldBe
                ChapterListNames.Look(names = mapOf(21L to "First $NAME"), engines = setOf("First"))
            App(this).fromList(chapter)
            App(this).readRow(row, TEXT).title shouldBe "First $NAME"
            first.requests shouldBe emptyList()
        }

    // The database alone holds the new one, as the folder refused it and the app was killed
    @Test
    fun `a name bought after one left as it was is filed as the newer`() = runTest {
        val chapter = leftAsItWas()
        preferences.translateChapterNames().set(true)
        val refused = App(this)
        refused.files.refuses = true
        refused.fromList(chapter)
        first.requests.clear()
        App(this).fromList(chapter)

        App(this).kept(chapter) shouldBe mapOf(21L to "First Madrid")
        first.requests shouldBe emptyList()
    }

    @Test
    fun `a tap files a name bought for another chapter, so it stays when that one is deleted`() = runTest {
        val app = App(this)
        val other = MANGA.copy(chapterId = 11, chapterUrl = "/c/11")
        app.fromList(MANGA)
        app.fromList(MANGA, other)
        app.storage.forget(listOf(MANGA)) {} shouldBe true

        App(this).kept(other) shouldBe mapOf(11L to "First $NAME")
    }

    @Test
    fun `two chapters of one name given Translate again share one request, and each keeps its answer`() = runTest {
        val app = App(this)
        val other = MANGA.copy(chapterId = 11, chapterUrl = "/c/11")
        app.fromList(MANGA, other)
        app.storage.renew(listOf(MANGA, other), "en") {}
        first.requests.clear()
        app.fromList(MANGA, other)
        timesSent shouldBe 1
        app.storage.forget(listOf(other)) {} shouldBe true

        App(this).kept(MANGA) shouldBe mapOf(10L to "First $NAME")
    }

    @Test
    fun `an unchanged answer beside text does not hide another bought beside text`() = runTest {
        sourceLanguage = "es"
        val app = App(this)
        val a = novelRow(21, "Madrid")
        val b = novelRow(22, "Madrid")
        val _ = app.readRow(a, TEXT)
        app.storage.renew(listOf(translatedChapter(NOVEL, b)), "en") {}
        first.asItWas = setOf("Madrid")
        val _ = app.readRow(b, TEXT)
        val look = App(this).list.look(listOf(translatedChapter(NOVEL, a)), "en")
        look.names shouldBe mapOf(21L to "First Madrid")
    }

    @Test
    fun `a name rightly left as it was does not turn back into its old one`() = runTest {
        val chapter = leftAsItWas()

        App(this).kept(chapter) shouldBe emptyMap()
    }

    private fun namesFile() = root.walk().first { it.name.startsWith("names.en.") }

    private fun many(count: Int) = Array(count) { SERIES.chapter(100L + it, "제${it}화 이름", "/c/$it") }

    private class Carries(private val rows: MutableList<PendingCarry>) : PendingCarries {
        override suspend fun all() = rows.toList()

        override suspend fun drop(carries: List<PendingCarry>) {
            rows -= carries
        }

        override suspend fun chapterAt(type: StoredType, owner: Long, url: String): Long? = null
    }

    // Told as it lands and read back alike, by either type's list
    @ParameterizedTest(name = "{0}")
    @EnumSource(StoredType::class)
    fun `names show the merged series' spelling and are kept in their own`(type: StoredType) = runTest {
        val chapter = chapterOf(type)
        first.listed = { names -> names.map { "the First $it" } }
        val own = GlossaryTerm("서윤", "First", learned = true)
        spellings.members = listOf(
            EntryId.of(type, 2) to listOf(own.copy(target = "Furst")),
            chapter.series to listOf(own),
        )
        val app = App(this)

        val landed = app.fromList(chapter).look.names[chapter.chapterId]
        val merged = app.kept(chapter)[chapter.chapterId]
        spellings.members = emptyList()
        val alone = app.kept(chapter)[chapter.chapterId]

        listOf(landed, merged, alone) shouldBe listOf("the Furst $NAME", "the Furst $NAME", "the First $NAME")
    }

    private companion object {
        const val NAME = "제1장 서윤"
        const val SWAPPED = "제1장 Seo-yun"
        val SERIES = TranslatedSeries.manga(1, 7, "/m")
        val MANGA = SERIES.chapter(10, NAME, "/c/1")
        val NOVEL = Novel.create().copy(id = 1, source = "src", url = "/n", title = "Novel")
        val NOVEL_ROW = NovelChapter(
            id = 10L, novelId = 1L, url = "/c", name = NAME, read = false, bookmark = false, lastTextProgress = 0L,
            chapterNumber = 1.0, sourceOrder = 0L, dateFetch = Instant.fromEpochMilliseconds(0L), dateUpload = null,
            page = "", scanlator = null,
        )
        val TEXT = NovelChapterContent("<p>가</p><p>나</p>", isPlainText = false)
        val HEADED = NovelChapterContent("<p>$NAME</p><p>가</p>", isPlainText = false)

        private val BOTH = listOf(false, true)

        @JvmStatic
        fun cases() = StoredType.entries.flatMap { type ->
            BOTH.flatMap { apart ->
                BOTH.flatMap { listFirst ->
                    BOTH.flatMap { toggled ->
                        // Only the cache is left, which is by the setting
                        Since.entries.filterNot { toggled && listFirst && it == Since.FILES_GONE }
                            .map { arrayOf<Any>(type, apart, listFirst, toggled, it) }
                    }
                }
            }
        }

        @JvmStatic
        fun keys(): List<Array<Any>> {
            fun manga(apart: Boolean, extra: Boolean, key: String) =
                arrayOf<Any>(StoredType.MANGA, apart, extra, listOf(key))
            val text = listOf(
                "127b267bf404049dc363c827be3cc3ca7dd7190bbdf42de575ad632503698255",
                "7801a71cca1478d4e637a421157fea325005127e0b911b7fdd7861f53884e808",
            )
            val carried = listOf(
                "6a37c04b9222fbed7686f5aeaf4e9334672997d352e975fb789bd4037d490583",
                "e73d6f0b0f342f5e9cabec564b249c1d6f8e57b8544c396fdbfaa1d9b1f2286f",
            )
            fun novel(apart: Boolean, extra: Boolean, name: String) =
                arrayOf<Any>(StoredType.NOVELS, apart, extra, (if (extra) carried else text) + name)
            return listOf(
                manga(false, false, "ee04c9c96ce679ce0cd1456b1c8f16487e657f049662b313c673299dd1c3af13"),
                manga(true, false, "200fcd1e197a0e878a2500b514d839e1ee7e78d54a11224fd0a60a6a149dfcca"),
                manga(false, true, "79f40f0f2581691a1b49d27db4ba0c4f191d4261b08c9434afa91417efaebf35"),
                manga(true, true, "6ac0cb4bf638fa8281c3d704afc926ab08873f260b85b9afa2052c4a25859a97"),
                novel(false, false, "949db5d74773006e8cb328fdffb977a3b437d5bf5dc0b1a186f0de67f39e5e16"),
                novel(true, false, "9513d15044c7507267857e609c008b0f1fb60bd1868c92096eb08579f7cc79f8"),
                novel(false, true, "a4064e409a04ce1cc3282d1b71326c177d28ea1c5369c3065038707776871f17"),
                novel(true, true, "a41bd58842cfcca0c7fe5a61d3a52ee74b1a23c62e41add9b9b2dcb60623c575"),
            )
        }
    }
}
