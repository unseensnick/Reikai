@file:OptIn(EngineTransport::class)

package reikai.translate

import eu.kanade.domain.manga.interactor.SetMangaViewerFlags
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.jsoup.Jsoup
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.MethodSource
import org.junit.jupiter.params.provider.ValueSource
import reikai.domain.db.PassThroughTransactions
import reikai.domain.entry.EntryId
import reikai.domain.library.StoredType
import reikai.domain.local.LocalChapterMoveRepository
import reikai.domain.novel.NovelRepository
import reikai.domain.novel.NovelTranslation
import reikai.domain.novel.interactor.NovelGroupChapters
import reikai.domain.novel.interactor.SetNovelViewerFlags
import reikai.domain.novel.model.Novel
import reikai.domain.novel.model.NovelChapter
import reikai.domain.translate.AppLanguage
import reikai.domain.translate.CachedChapter
import reikai.domain.translate.EntryTranslationSettings
import reikai.domain.translate.EntryTranslationSettingsRepository
import reikai.domain.translate.FakeEntryTranslationSettings
import reikai.domain.translate.FakeEpochFiles
import reikai.domain.translate.FakeGlossaryRepository
import reikai.domain.translate.GlossaryTerm
import reikai.domain.translate.GlossaryUses
import reikai.domain.translate.ImproveEnglish
import reikai.domain.translate.MemoryTranslationCache
import reikai.domain.translate.NoPendingCarries
import reikai.domain.translate.RenewedChapter
import reikai.domain.translate.TranslationCacheRepository
import reikai.domain.translate.TranslationFilesStub
import reikai.domain.translate.TranslationPreferences
import reikai.domain.translate.TranslationPrompt
import reikai.novel.content.NovelChapterContent
import reikai.novel.export.TranslatedExport
import reikai.presentation.recents.EmittingPreferenceStore
import reikai.translate.TranslationStatus.Reason
import reikai.translate.engine.EngineSelection
import reikai.translate.engine.EngineTransport
import reikai.translate.engine.Readiness
import reikai.translate.engine.ReadsImages
import reikai.translate.engine.Spending
import reikai.translate.engine.TagHandling
import reikai.translate.engine.TranslationEngine
import reikai.translate.engine.TranslationRequest
import reikai.translate.engine.TranslationResult
import reikai.translate.page.RegionKind
import reikai.translate.page.model.PageModels
import reikai.util.mockIoDispatcher
import reikai.util.resetIoDispatcher
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.repository.MangaRepository
import java.util.Locale
import kotlin.time.Instant

/** Whether a chapter is translated, from which language, and what the reader is shown. */
class ChapterTranslationServiceTest {

    private class Engine(
        override val name: String = "Engine",
        override var cacheKey: String = "9",
        override val id: Long = 9L,
    ) : TranslationEngine {
        override var requiresApiKey = false
        override val isOffline = false
        override val tags = TagHandling.AS_WRITTEN
        var fail = false
        val requests = mutableListOf<List<String>>()
        val contexts = mutableListOf<Int>()
        val learning = mutableListOf<Boolean>()
        val prompts = mutableListOf<String?>()
        val terms = mutableListOf<List<Pair<String, String>>>()
        val targets = mutableListOf<String>()
        override var takesPrompt = true
        var stop: () -> Unit = {}

        // Holds each request open until completed, so a test can act while one is in flight
        var gate: CompletableDeferred<Unit>? = null

        // As a model did on a device: a title beside its text kept as it was while names are asked for
        var keepsTitlesWhileLearning = false
        var blanks = emptySet<String>()
        var ready = Readiness.READY
        override suspend fun readiness(from: String, to: String) = ready

        override suspend fun translate(request: TranslationRequest): TranslationResult {
            // As every network engine does once its request is built
            currentCoroutineContext()[SpendGate]?.check(this)
            requests += request.texts
            contexts += request.context.size
            learning += request.learnNames
            prompts += request.prompt
            terms += request.terms
            targets += request.to
            gate?.await()
            stop()
            if (fail) return TranslationResult.Error("down", TranslationResult.ErrorCode.NETWORK_ERROR)
            return TranslationResult.Success(
                request.texts.map {
                    when {
                        it in blanks -> ""
                        keepsTitlesWhileLearning && request.learnNames && it == "Chapter" -> it
                        else -> "EN $it"
                    }
                },
            )
        }
    }

    private class Folder : TranslationFilesStub() {
        val deleted = mutableListOf<Long>()
        val finished = mutableMapOf<Long, String?>()

        // Those a test records as translated whole before
        val recorded = mutableSetOf<Long>()
        override suspend fun finished(chapters: List<TranslatedChapter>, to: String): Map<Long, String>? =
            chapters.map { it.chapterId }.filter { it in recorded }.associateWith { "" }

        // As the folder does, true only when the record changed
        override suspend fun finish(chapter: TranslatedChapter, to: String, name: String?): Boolean {
            val changed = chapter.chapterId !in finished || finished[chapter.chapterId] != name
            finished[chapter.chapterId] = name
            return changed
        }

        // Whether it reads what it was written, for a test in which the database has forgotten it
        var reads = false
        override suspend fun read(chapter: TranslatedChapter, to: String) =
            if (reads) written.fold(emptyMap(), Map<String, String>::plus) else emptyMap()
        val written = mutableListOf<Map<String, String>>()
        private var names = KeptNames()
        override suspend fun readNames(chapters: List<TranslatedChapter>, to: String, afresh: Boolean) =
            if (reads) names else KeptNames()
        override suspend fun writeNames(
            names: Map<TranslatedChapter, Collection<NameAnswer>>,
            to: String,
        ): Boolean {
            this.names += names.values.flatten()
            return true
        }
        private val filed = mutableMapOf<Long, Set<String>>()

        // A folder gone since (the storage location changed, or deleted in a file manager): it reads as empty, keeps
        // nothing written, and cannot tell what it kept
        var lost = false
        override suspend fun write(chapter: TranslatedChapter, to: String, entries: Map<String, String>): Boolean {
            written += entries
            if (!lost) filed[chapter.chapterId] = filed[chapter.chapterId].orEmpty() + entries.keys
            return true
        }
        override suspend fun delete(chapters: List<TranslatedChapter>): Boolean {
            deleted += chapters.map { it.chapterId }
            finished -= chapters.map { it.chapterId }.toSet()
            filed -= chapters.map { it.chapterId }.toSet()
            return true
        }
        override suspend fun storedKeys(chapters: List<TranslatedChapter>) =
            chapters.flatMap { filed[it.chapterId].orEmpty() }.toSet()
    }

    private val engine = Engine()
    private val rows = MemoryTranslationCache()
    private val cache = object : TranslationCacheRepository by rows {
        var failing = false

        // Run as a mark is written, as a run checks whether it goes on
        var renewing: () -> Unit = {}

        override suspend fun renew(chapters: Collection<RenewedChapter>, at: Long) {
            renewing()
            if (failing) error("disk") else rows.renew(chapters, at)
        }

        override suspend fun forget(keys: Collection<String>, chapters: Collection<CachedChapter>) =
            if (failing) error("disk") else rows.forget(keys, chapters)
    }
    private val folder = Folder()
    private val epochs = FakeEpochFiles()
    private val storage = TranslationStorage(cache, folder, NoPendingCarries)
    private var appLanguage = "en"
    private val preferences = TranslationPreferences(EmittingPreferenceStore(), AppLanguage { appLanguage }).apply {
        enabled().set(true)
        translateNovels().set(true)
        targetLanguage().set("en")
    }
    private var sourceLanguage = "ko"
    private var selected: TranslationEngine? = engine

    // One picked but not set up, as its key is gone
    private var picked: TranslationEngine? = null
    private var backup: TranslationEngine? = null
    private var identifiedAs: String? = null
    private var identified = 0
    private val settings = FakeEntryTranslationSettings()
    private val glossary = FakeGlossaryRepository()

    private val spellings = FakeSpellings()

    private var novel = Novel.create().copy(id = 1, source = "src", url = "/n", title = "Novel")
    private val chapter = NovelChapter(
        id = 10L, novelId = 1L, url = "/c", name = "Chapter", read = false, bookmark = false, lastTextProgress = 0L,
        chapterNumber = 1.0, sourceOrder = 0L, dateFetch = Instant.fromEpochMilliseconds(0L), dateUpload = null,
        page = "", scanlator = null,
    )

    private val modelsChanged = MutableSharedFlow<Unit>()

    private val engines = object : EngineSelection {
        override fun selected() = selected

        override fun picked() = picked ?: selected

        override fun backup() = backup

        override val modelsChanged = this@ChapterTranslationServiceTest.modelsChanged

        override fun imageReader() = imageReader
    }

    private val imageReader = mockk<TranslationEngine>(relaxed = true, moreInterfaces = arrayOf(ReadsImages::class))

    private var modelsHere = false
    private val pageModels = MutableStateFlow(ModelsState.READY)
    private val models = mockk<PageModels> {
        every { checksReady() } answers { modelsHere }
        every { state } returns pageModels
    }

    private var replayed = 0
    private val moves = mockk<LocalChapterMoveRepository> { coEvery { replayCarries() } answers { replayed++ } }

    // Either may remove what kept a local move's carry from holding, which others wait for
    @ParameterizedTest(name = "{0}")
    @CsvSource("Delete translation", "Clear translations")
    fun `a carry still waiting is tried again once translations are deleted`(verb: String) = runTest {
        when (verb) {
            "Delete translation" -> service().forgetTranslated(listOf(translatedChapter(novel, chapter)))
            else -> service().clearTranslated()
        }

        replayed shouldBe 1
    }

    private fun TestScope.service() = ChapterTranslator(
        this,
        storage,
        glossary,
        EchoedAnswers {
            null
        },
        PaidRequests(),
    ).let { translator ->
        service(translator)
    }

    private fun TestScope.service(translator: ChapterTranslator): ChapterTranslationService {
        val names = ChapterNameTranslation(
            preferences,
            TranslationPlanning(preferences, engines, glossary, models, spellings),
            SeriesTranslationSettings(settings, epochs, PassThroughTransactions),
            translator,
            storage,
            { null },
        )
        val novels = mockk<NovelRepository> {
            coEvery { getById(any()) } answers { novel.takeIf { it.id == firstArg<Long>() } }
            coEvery { getByIds(listOf(1L)) } answers { listOf(novel) }
        }
        val mangas = mockk<MangaRepository> {
            coEvery { getMangaByIds(listOf(5L)) } returns
                listOf(Manga.create().copy(id = 5, source = 3, url = "/m", title = "Manga"))
        }
        val identifier = ChapterLanguage {
            identified++
            identifiedAs
        }
        val seriesSettings = SeriesTranslationSettings(settings, epochs, PassThroughTransactions)
        val languages = SeriesLanguage(
            preferences,
            seriesSettings,
            mangas,
            novels,
            mockk(),
            mockk { coEvery { langOf("src") } answers { sourceLanguage } },
            mockk(),
            identifier,
        )
        return ChapterTranslationService(
            preferences,
            engines,
            translator,
            storage,
            novels,
            languages,
            settings,
            seriesSettings,
            glossary,
            identifier,
            TranslationPlanning(preferences, engines, glossary, models, spellings),
            names,
            TranslationRun(this, translator, storage, names),
            moves,
            backgroundScope,
        )
    }

    private fun html(text: String) = NovelChapterContent(text, isPlainText = false)

    // Chapter 10 as the queue file keeps it, which names no language, run by a job that opened no screen
    private suspend fun TestScope.runSavedQueue() {
        val subject = NovelQueueSubject(
            chapters = mockk { coEvery { getById(10) } returns chapter },
            prepared = mockk { coEvery { of(chapter) } returns html("<p>가</p>") },
            service = service(),
            novels = mockk {
                coEvery { getById(1) } returns novel
                coEvery { getByIds(any()) } returns listOf(novel)
            },
            setFlags = mockk(),
            downloads = mockk { every { downloadedChapterIds(any<Novel>(), any()) } returns emptySet() },
            groupChapters = mockk { coEvery { groupChapters(1) } returns NovelGroupChapters(emptyList()) },
            preferences = preferences,
            sources = mockk(relaxed = true),
            mergeManager = mockk(),
        )
        TranslationQueue(
            listOf(subject),
            object : TranslationQueueStore {
                override suspend fun load() = listOf(QueueEntry(id = 1, seriesId = 1, chapterId = 10, sourceOrder = 0))
                override suspend fun save(entries: List<QueueEntry>) = true
            },
            MutableStateFlow(false),
            MutableStateFlow(false),
            this,
            engines,
            payees = { null },
            isOn = { true },
            settingsVersion = { 0L },
            parallel = { 1 },
            wholeRun = { null },
            storage.taps,
            storage::forgetSpent,
        ) {}.run()
    }

    @Test
    fun `a queued chapter goes in the app's language as it is when it runs, not the phone's`() = runTest {
        val phone = Locale.getDefault()
        Locale.setDefault(Locale.FRENCH)
        preferences.targetLanguage().set("")
        try {
            runSavedQueue()
            appLanguage = "es"
            runSavedQueue()
        } finally {
            Locale.setDefault(phone)
        }

        engine.targets.distinct() shouldBe listOf("en", "es")
    }

    private suspend fun TestScope.translate(
        content: NovelChapterContent = html(
            "<p>가</p><p>나</p>",
        ),
        consent: Consent = Consent.FREE,
    ) =
        service().translate(chapter, content, consent) { true }

    // Whichever engine answers, a chapter nobody opened must cost nothing
    @ParameterizedTest(name = "on the phone {0}, backup {1}: {2}")
    @CsvSource("true, none, true", "true, free, true", "true, charging, false", "false, none, false")
    fun `every neighbour is made ready ahead only where no engine that could answer charges`(
        onPhone: Boolean,
        second: String,
        ahead: Boolean,
    ) = runTest {
        selected = mockk(relaxed = true) { every { isOffline } returns onPhone }
        backup = mockk<TranslationEngine>(relaxed = true) { every { chargesPerUse } returns (second == "charging") }
            .takeIf { second != "none" }

        service().readAheadIsFree shouldBe ahead
    }

    @ParameterizedTest
    @CsvSource("0, NOT_ASKED, true, 4", "10, NOT_ASKED, false, 5", "0, INCOMPLETE, false, 5")
    fun `a tap on a series counts for a chapter reached waiting, not for one recorded whole or failed`(
        whole: Long,
        shown: Reason,
        counts: Boolean,
        left: Int,
    ) = runTest {
        engine.requiresApiKey = true
        val service = service()
        val payees = requireNotNull(service.payees)
        val asked = AskedChapters(StoredType.NOVELS, MutableStateFlow(emptyMap()), { payees }, TranslationTaps())
        val earlier = translatedChapter(novel, chapter.copy(id = 9L, url = "/b"))
        asked.askAhead(earlier, setOf(earlier.owner.address), payees, more = 5)
        folder.recorded += whole

        val counted = service.reached(asked, chapter, TranslationStatus.Original(shown))

        counted shouldBe counts
        asked.left(earlier.owner.address).first() shouldBe left
    }

    @Test
    fun `translation is off until asked for`() = runTest {
        preferences.translateNovels().set(false)

        (translate().status to engine.requests) shouldBe (TranslationStatus.Off to emptyList<List<String>>())
    }

    @Test
    fun `with translation switched off a chapter is not translated, whatever its own switch says`() = runTest {
        preferences.enabled().set(false)
        novel = novel.copy(viewerFlags = NovelTranslation.flagOf(true))

        (translate().status to service().translates(novel.viewerFlags)) shouldBe (TranslationStatus.Off to false)
        engine.requests.shouldBeEmpty()
    }

    @Test
    fun `translation on with no engine set up says so`() = runTest {
        selected = null

        translate().status shouldBe TranslationStatus.Original(Reason.NO_ENGINE)
    }

    // Whether an engine could improve it is the reader line's to say; the status says only that it needed no
    // translation, which an export must tell apart from translation switched off
    @ParameterizedTest(name = "engine reads prompts {0}")
    @ValueSource(booleans = [true, false])
    fun `a novel already in the target language is shown as written, whichever engine is picked`(
        readsPrompts: Boolean,
    ) = runTest {
        preferences.targetLanguage().set("ko-KR")
        engine.takesPrompt = readsPrompts

        (translate().status.toString() to engine.requests) shouldBe ("AsWritten" to emptyList<List<String>>())
    }

    @Test
    fun `a chapter with no text is told apart from translation switched off`() = runTest {
        translate(html("<p><img src=\"a.png\"></p>")).status.toString() shouldBe "NoText"
    }

    @Test
    fun `a translated chapter says from what and by which engine, each stretch marked with its original`() = runTest {
        val result = translate()

        result.status shouldBe TranslationStatus.Translated("Engine", "ko", "en")
        result.content.text shouldBe
            "<p><span data-rk-src=\"0\">EN 가</span></p><p><span data-rk-src=\"1\">EN 나</span></p>"
    }

    // A Korean chapter with a paragraph of Latin letters, which the device identifies as given; NOTE is that paragraph
    @ParameterizedTest(name = "{0}")
    @CsvSource(
        delimiter = '|',
        nullValues = ["null"],
        textBlock = """
        a note in the target language    | A note from the author, thank you | en   | 가;Chapter
        a note in another language       | A note from the author, thank you | fr   | 가;NOTE;Chapter
        a line too short to tell         | Note from me                      | en   | 가;NOTE;Chapter
        no identification on the device  | A note from the author, thank you | null | 가;NOTE;Chapter""",
    )
    fun `a paragraph already in the target language is left as written and never sent`(
        case: String,
        note: String,
        identified: String?,
        sent: String,
    ) = runTest {
        identifiedAs = identified

        val result = translate(NovelChapterContent("<p>가</p><p>$note</p>", isPlainText = false))

        engine.requests.flatten() shouldBe sent.split(";").map { if (it == "NOTE") note else it }
        // Kept, it is rebuilt as itself; sent, as the engine answered it
        result.content.text shouldContain if ("NOTE" in sent) "EN $note" else ">$note<"
    }

    // Identifying a paragraph takes about 6 ms on a low-end phone, so only one that could be in the target is asked about
    @ParameterizedTest(name = "a chapter in {0}: {1} asked about")
    @CsvSource("ko, 1", "fr, 0")
    fun `only a paragraph without a CJK chapter's own characters is identified`(from: String, asked: Int) = runTest {
        sourceLanguage = from
        identifiedAs = "en"

        val _ = translate(
            NovelChapterContent("<p>가나다라마바사아자차카타파하거너더러머버서어</p><p>A note from the author, thanks</p>", false),
        )

        identified shouldBe asked
    }

    @Test
    fun `a paragraph of a Korean sentence and one already in the target keeps the Korean translated`() = runTest {
        identifiedAs = "en"
        // Longer than one piece, so its two sentences go as two units
        val korean = "가".repeat(TranslationSegments.MAX_PIECE) + "."

        val result = translate(NovelChapterContent("<p>$korean A note from the author, thank you.</p>", false))

        result.content.text shouldContain "EN $korean"
    }

    @Test
    fun `a chapter of nothing but paragraphs already in the target language sends only its name`() = runTest {
        identifiedAs = "en"

        val result = translate(NovelChapterContent("<p>A note from the author, thank you</p>", isPlainText = false))

        engine.requests shouldBe listOf(listOf("Chapter"))
        result.content.text shouldContain ">A note from the author, thank you<"
    }

    @Test
    fun `a plain-text chapter is translated in its escaped HTML form`() = runTest {
        val result = translate(NovelChapterContent("가 < 나\n\n다", isPlainText = true))

        (result.content.isPlainText to engine.requests.single()) shouldBe (false to listOf("가 < 나", "다", "Chapter"))
        result.content.text shouldContain "<p><span data-rk-src=\"0\">EN 가 &lt; 나</span></p>"
    }

    @ParameterizedTest(name = "{0} is {1}")
    @CsvSource("Español, es", "all, auto", "'', auto", "ko, ko")
    fun `a source's language reaches the engine as its code, several or none as auto`(declared: String, sent: String) {
        ChapterTranslationService.engineLanguage(declared) shouldBe sent
    }

    @Test
    fun `a chapter with one short line answered before is told barely translated`() = runTest {
        val _ = translate()

        val result = translate(html("<p>가</p><p>${"다".repeat(100)}</p>"), consent = Consent.KeptOnly)

        result.status shouldBe TranslationStatus.Original(Reason.NOT_ASKED, partly = true, barely = true)
    }

    @Test
    fun `a caller that may not pay is shown what is stored, the rest in the original`() = runTest {
        val _ = translate()
        engine.requests.clear()
        rows.rows.remove(
            ChapterTranslator.unitKey(
                service().plan(chapter, html("<p>가</p><p>나</p>")).let {
                    (it as ChapterTranslationService.Planned.Job).spec
                },
                "나",
            ),
        )

        val result = translate(consent = Consent.KeptOnly)

        (result.status to engine.requests) shouldBe
            (TranslationStatus.Original(Reason.NOT_ASKED, partly = true) to emptyList<List<String>>())
        result.content.text shouldBe "<p><span data-rk-src=\"0\">EN 가</span></p><p>나</p>"
        result.answeredBy shouldBe "Engine"
    }

    // Its answered lines were paid for, so they stay on screen with the failure and Retry, the chapter not translated
    @ParameterizedTest(name = "{0}")
    @CsvSource("the engine fails, NETWORK_ERROR", "the phone is full, STORAGE_FAILED")
    fun `a chapter that fails part way shows the lines it has, and why`(
        case: String,
        why: TranslationResult.ErrorCode,
    ) = runTest {
        val _ = translate(html("<p>가</p>"))
        if (why == TranslationResult.ErrorCode.STORAGE_FAILED) rows.full = true else engine.fail = true

        val result = translate()

        val status = result.status as TranslationStatus.Original
        (status.reason to status.error) shouldBe (Reason.ENGINE_FAILED to why)
        result.content.text shouldContain "<span data-rk-src=\"0\">EN 가</span>"
        result.answeredBy shouldBe "Engine"
    }

    @Test
    fun `a chapter that fails with nothing answered shows its original`() = runTest {
        engine.fail = true

        val result = translate()

        (result.content.text to result.answeredBy) shouldBe ("<p>가</p><p>나</p>" to null)
    }

    @Test
    fun `a source of several languages is read for its own and sent as that`() = runTest {
        sourceLanguage = "all"
        identifiedAs = "ja"

        translate().status shouldBe TranslationStatus.Translated("Engine", "ja", "en")
    }

    @ParameterizedTest(name = "global {0}, novel {1}: from {2}")
    @CsvSource("auto, , ko", "ja, , ja", "ja, zh, zh", "ja, auto, ko")
    fun `the novel's own language wins, then the global one, and Detect at either reads the source`(
        global: String,
        own: String?,
        from: String,
    ) = runTest {
        preferences.sourceLanguage().set(global)
        own?.let { settings.setSourceLanguage(StoredType.NOVELS, 1, it) }

        translate().status shouldBe TranslationStatus.Translated("Engine", from, "en")
    }

    @Test
    fun `a source of several languages the build cannot read is sent as auto`() = runTest {
        sourceLanguage = "all"

        translate().status shouldBe TranslationStatus.Translated("Engine", "auto", "en")
    }

    @Test
    fun `a chapter whose model is still downloading is shown in its original, with no call`() = runTest {
        engine.ready = Readiness.DOWNLOADING

        (translate().status to engine.requests) shouldBe
            (TranslationStatus.Original(Reason.DOWNLOADING) to emptyList<List<String>>())
    }

    // What is kept needs no engine, and an export of originals would replace an earlier one of the translation
    @ParameterizedTest(name = "{0}")
    @CsvSource("DOWNLOADING", "UNSUPPORTED")
    fun `a stored translation is shown while the engine cannot translate`(state: Readiness) = runTest {
        val _ = translate()
        engine.ready = state

        translate().status shouldBe TranslationStatus.Translated("Engine", "ko", "en")
    }

    // The first two are read by their notes, as no engine names their keys; one only without its key names its own
    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = ["none is picked", "one never used is picked, not set up", "its own lost its key"])
    fun `a chapter translated whole is shown so while no engine is set up`(engines: String) = runTest {
        folder.reads = engines != "its own lost its key"
        val _ = translate()
        if (folder.reads) rows.rows.clear()
        selected = null
        picked = when (engines) {
            "none is picked" -> null
            "its own lost its key" -> engine
            else -> Engine(name = "Other", cacheKey = "10", id = 10L)
        }
        engine.requests.clear()

        val whole = translate()
        val another = translate(html("<p>가</p><p>다</p>"))

        whole.status shouldBe TranslationStatus.Translated("Engine", "ko", "en")
        (another.status as TranslationStatus.Original).reason shouldBe Reason.NO_ENGINE
        engine.requests.shouldBeEmpty()
    }

    // In the reader and in a book alike, whoever is picked now
    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = ["another engine", "another engine without its key", "no engine"])
    fun `lines an earlier engine translated are shown and credited to it in a chapter short of whole`(now: String) =
        runTest {
            folder.reads = true
            val _ = translate()
            val other = Engine(name = "Other", cacheKey = "10", id = 10L)
            selected = other.takeIf { now == "another engine" }
            picked = other.takeIf { now != "no engine" }

            val partly = translate(html("<p>가</p><p>다</p>"), consent = Consent.KeptOnly)
            val book = TranslatedExport(withOriginals = false)
            val written = book.text("Chapter", "<p>stored</p>", partly, "en").html

            (partly.status as TranslationStatus.Original).partly shouldBe true
            partly.answeredBy shouldBe "Engine"
            written shouldContain "EN 가"
            (book.credits.translators to book.partly) shouldBe (listOf("Engine") to 1)
        }

    // Each line by who gave it: kept from before, or answered now
    @Test
    fun `a chapter two engines translated in part credits each`() = runTest {
        folder.reads = true
        val _ = translate(html("<p>가</p>"))
        val other = Engine(name = "Other", cacheKey = "10", id = 10L)
        selected = other
        picked = other

        val whole = translate(html("<p>가</p><p>다</p>"))
        val partly = translate(html("<p>가</p><p>다</p><p>라</p>"), consent = Consent.KeptOnly)

        (whole.answeredBy to partly.answeredBy) shouldBe ("Other + Engine" to "Other + Engine")
    }

    // The mark is no engine's answer
    @Test
    fun `lines the backup alone translated are credited to it in a chapter short of whole`() = runTest {
        engine.fail = true
        backup = Engine("Backup", cacheKey = "backup").apply { blanks = setOf("다") }

        val partly = translate(html("<p>가</p><p>다</p><p>…!</p>"))

        partly.isPartly shouldBe true
        partly.answeredBy shouldBe "Backup"
    }

    @Test
    fun `what the backup translated before Translate again is credited to it`() = runTest {
        folder.reads = true
        engine.fail = true
        backup = Engine("Backup", cacheKey = "backup")
        val _ = translate()
        val _ = service().renew(listOf(translatedChapter(novel, chapter)))

        translate(consent = Consent.KeptOnly).answeredBy shouldBe "Backup"
    }

    @Test
    fun `what a chapter held before Translate again is credited to who gave it`() = runTest {
        folder.reads = true
        val _ = translate()
        val _ = service().renew(listOf(translatedChapter(novel, chapter)))
        val other = Engine(name = "Other", cacheKey = "10", id = 10L)
        selected = other
        picked = other

        val held = translate(consent = Consent.KeptOnly)

        held.content.text shouldContain "EN 가"
        held.answeredBy shouldBe "Engine"
    }

    // An engine that reads no prompt rewrites nothing, but the rewrite was paid for
    @Test
    fun `a chapter Improve English rewrote stays so under an engine that reads no prompt`() = runTest {
        folder.reads = true
        preferences.targetLanguage().set("ko")
        preferences.improveEnglish().set(TranslationPrompt.FIX)
        engine.takesPrompt = true
        val improved = translate()
        rows.rows.clear()
        selected = Engine(name = "Other", cacheKey = "10", id = 10L).apply { takesPrompt = false }

        val after = translate()
        val another = translate(html("<p>다</p>"))

        improved.status shouldBe TranslationStatus.Polished("Engine")
        (after.status to after.content.text) shouldBe (improved.status to improved.content.text)
        (another.status to another.content.text) shouldBe (TranslationStatus.AsWritten to "<p>다</p>")
    }

    @Test
    fun `a chapter Improve English cannot rewrite under an engine that reads no prompt keeps its names respelled`() =
        runTest {
            sourceLanguage = "en"
            preferences.improveEnglish().set(TranslationPrompt.FIX)
            glossary.put(StoredType.NOVELS, novel.id, GlossaryTerm("Reon", "Leon"))
            engine.takesPrompt = false

            val shown = translate(html("<p>Reon met Reonard.</p>"))

            (shown.status to Jsoup.parse(shown.content.text).text()) shouldBe
                (TranslationStatus.AsWritten to "Leon met Reonard.")
            engine.requests.shouldBeEmpty()
        }

    // The reader, read aloud and the export all read a chapter here
    @ParameterizedTest(name = "a tap that may pay {0}")
    @ValueSource(booleans = [true, false])
    fun `a chapter translated before the engine was changed is shown so, credited to the engine that made it`(
        mayPay: Boolean,
    ) = runTest {
        folder.reads = true
        val _ = translate()
        val other = Engine(name = "Other", cacheKey = "10", id = 10L)
        selected = other
        rows.rows.clear()

        val result = translate(consent = if (mayPay) Consent.FREE else Consent.KeptOnly)

        result.status shouldBe TranslationStatus.Translated("Engine", "ko", "en")
        other.requests.shouldBeEmpty()
    }

    // A caller that may pay would otherwise send the chapter to an engine with no model, whose failure a paid backup
    // then answers
    @Test
    fun `an export whose engine's model is away asks for nothing, though it may pay`() = runTest {
        engine.ready = Readiness.DOWNLOADING

        val result = service().translateInto("en", chapter, html("<p>가</p><p>나</p>"), Consent.FREE) { true }

        (result.status to engine.requests) shouldBe
            (TranslationStatus.Original(Reason.DOWNLOADING) to emptyList<List<String>>())
    }

    @Test
    fun `a chapter whose series' folder epochs cannot be read is not paid for under the database's`() = runTest {
        epochs.kept[TranslatedSeries.novel(novel.id, novel.source, novel.url)] = null

        (translate().status to engine.requests) shouldBe
            (TranslationPlanning.FOLDER_UNREADABLE to emptyList<List<String>>())
    }

    @Test
    fun `a pair the engine cannot translate says so`() = runTest {
        engine.ready = Readiness.UNSUPPORTED

        translate().status shouldBe TranslationStatus.Original(Reason.UNSUPPORTED_LANGUAGE)
    }

    @Test
    fun `a chapter nobody wanted any more is shown in its original`() = runTest {
        var wanted = true
        engine.stop = { wanted = false }

        val result = service().translate(
            chapter,
            html(
                (1..30).joinToString("") {
                    "<p>가$it</p>"
                },
            ),
            Consent.FREE,
        ) { wanted }

        (result.status to result.content.text.startsWith("<p>가1</p>")) shouldBe
            (TranslationStatus.Original(Reason.STOPPED) to true)
    }

    @Test
    fun `a chapter let translate while nothing charged waits for a tap once its engine starts charging`() = runTest {
        engine.stop = { engine.requiresApiKey = true }

        val result = service().translate(
            chapter,
            html(
                (1..30).joinToString("") {
                    "<p>가$it</p>"
                },
            ),
            Consent.FREE,
        ) { true }

        ((result.status as TranslationStatus.Original).reason to engine.requests.size) shouldBe (Reason.NOT_ASKED to 1)
    }

    @ParameterizedTest(name = "global {0}, own {1}: translated {2}")
    @CsvSource("false, true, true", "true, false, false", "true, , true", "false, , false")
    fun `a novel's own switch wins over the global one`(global: Boolean, own: Boolean?, translates: Boolean) = runTest {
        preferences.translateNovels().set(global)
        novel = novel.copy(viewerFlags = NovelTranslation.flagOf(own))

        (translate().status is TranslationStatus.Translated) shouldBe translates
    }

    @Test
    fun `a forgotten chapter is translated again, its files deleted, while another of the same text is not`() =
        runTest {
            val other = chapter.copy(id = 11L, url = "/c2")
            val _ = translate()

            service().forgetTranslated(listOf(translatedChapter(novel, chapter))) shouldBe true
            val _ = translate()
            val _ = service().translate(other, html("<p>가</p><p>나</p>"), consent = Consent.FREE) { true }

            (engine.requests.size to folder.deleted) shouldBe (2 to listOf(chapter.id))
        }

    // Answers are keyed by what was sent, so a run after it reads none kept before; they stay until new ones replace them
    @Test
    fun `Translate again keeps a chapter's answers and finished mark, and asks it again`() = runTest {
        val _ = translate()
        val finishedBefore = folder.finished.keys.toSet()

        service().renew(listOf(translatedChapter(novel, chapter)))
        val finishedAfter = folder.finished.keys.toSet()
        val _ = translate()

        (finishedBefore to finishedAfter) shouldBe (setOf(chapter.id) to setOf(chapter.id))
        (engine.requests.size to folder.deleted) shouldBe (2 to emptyList<Long>())
    }

    // A paid chapter is kept until its replacement exists: Translate again with the engine failing shows what it held,
    // while the line says the engine failed
    @Test
    fun `a chapter translated again shows its old translation while the engine fails, saying so`() = runTest {
        val _ = translate()
        service().renew(listOf(translatedChapter(novel, chapter)))
        engine.fail = true

        val after = translate()

        (after.status as TranslationStatus.Original).reason shouldBe TranslationStatus.Reason.ENGINE_FAILED
        after.content.text shouldContain "EN 가"
    }

    // Nothing is keyed by an epoch any more, so no verb writes one to the folder for the database to keep in step with
    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = ["Translate", "Translate again", "Delete translation"])
    fun `no verb writes an epoch to the storage folder or the database`(verb: String) = runTest {
        val _ = translate()

        when (verb) {
            "Translate again" -> service().renew(listOf(translatedChapter(novel, chapter)))
            "Delete translation" -> {
                val _ = service().forgetTranslated(listOf(translatedChapter(novel, chapter)))
            }
            else -> Unit
        }

        epochs.kept shouldBe emptyMap()
        val held = settings.stored[novel.id]
        (listOfNotNull(held?.epoch) + held?.chapterEpochs?.values.orEmpty())
            .filter { it != EntryTranslationSettingsRepository.RETIRED } shouldBe emptyList()
    }

    @Test
    fun `a chapter planned with a backup engine shares its parts with one planned without`() = runTest {
        val without = (service().plan(chapter, html("<p>가</p>")) as ChapterTranslationService.Planned.Job)
        backup = Engine("Backup", cacheKey = "backup")

        val with = (service().plan(chapter, html("<p>가</p>")) as ChapterTranslationService.Planned.Job)

        (with.subject.plan.key == without.subject.plan.key) shouldBe true
    }

    // The name rides as a unit of its own, unless the chapter's text has a heading that reads as it
    @ParameterizedTest(name = "heading {0}: name is its own unit {1}")
    @CsvSource("false, true", "true, false")
    fun `a chapter's name counts apart only where it is no text of the chapter`(heading: Boolean, apart: Boolean) =
        runTest {
            val markup = mapOf(true to "<p>${chapter.name}</p><p>가</p>", false to "<p>가</p>").getValue(heading)

            val planned = service().plan(chapter, html(markup)) as ChapterTranslationService.Planned.Job

            (planned.spec.nameUnit == chapter.name) shouldBe apart
        }

    @Test
    fun `a chapter planned before Translate again files nothing after it`() = runTest {
        val planned = service().plan(chapter, html("<p>가</p>")) as ChapterTranslationService.Planned.Job
        service().renew(listOf(translatedChapter(novel, chapter)))

        storage.session().write(planned.spec.chapter, "en", mapOf("a" to "A"), planned.spec.stamp)

        folder.written shouldBe emptyList()
    }

    // A delete stops its runs before the work that fails, so a reader not told would sit on a run that is over; a
    // Translate again that could not be marked stopped none
    @ParameterizedTest(name = "{0}: planned again {1}")
    @CsvSource("Delete translation, true", "Translate again, false")
    fun `a verb that fails has an open reader plan again only where it stopped a run`(
        verb: String,
        again: Boolean,
    ) = runTest {
        val service = service()
        val replans = mutableListOf<Replan>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { service.replans.toList(replans) }
        cache.failing = true

        val thrown = runCatching {
            when (verb) {
                "Delete translation" -> {
                    val _ = service.forgetTranslated(listOf(translatedChapter(novel, chapter)))
                }
                else -> service.renew(listOf(translatedChapter(novel, chapter)))
            }
        }.exceptionOrNull()

        thrown?.message shouldBe "disk"
        replans shouldBe listOf(Replan.Ended(setOf(ChapterKey(StoredType.NOVELS, chapter.id)))).filter { again }
    }

    // Told it was over while the mark was being written, the run is not taken up again by itself
    @ParameterizedTest(name = "asked while the mark is written {0}, the mark written {1}: planned again {2} times")
    @CsvSource("true, false, 1", "false, false, 0", "true, true, 1")
    fun `a chapter whose run ends as Translate again fails is planned again`(
        asked: Boolean,
        written: Boolean,
        times: Int,
    ) = runTest {
        val service = service()
        val replans = mutableListOf<Replan>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { service.replans.toList(replans) }
        val (running, beside) = translatedChapter(novel, chapter).let { it to it.copy(chapterId = 77) }
        val stamp = storage.planStamp()
        cache.failing = !written
        cache.renewing = { if (asked) storage.isEnded(running, stamp) shouldBe true }

        val _ = runCatching { service.renew(if (written) listOf(running) else listOf(running, beside)) }

        replans shouldBe List(times) { Replan.Ended(setOf(running.key)) }
        storage.isEnded(running, stamp) shouldBe written
    }

    // A reader replanning on the change writes anew, so the old files must be gone by then
    @Test
    fun `old units files are deleted before Delete translation is announced`() = runTest {
        val service = service()
        val deletedAtReplan = mutableListOf<Int>()
        val watching = launch(UnconfinedTestDispatcher(testScheduler)) {
            service.replans.collect { deletedAtReplan += folder.deleted.size }
        }

        val _ = service.forgetTranslated(listOf(translatedChapter(novel, chapter)))
        watching.cancel()

        deletedAtReplan.distinct() shouldBe listOf(1)
    }

    // A caller that stays wanted through every replan (an export) is ended only by the verb's own stop
    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = ["Translate again", "Delete translation"])
    fun `a run begun before a renewal sends nothing more after it`(verb: String) = runTest {
        // The plan reads its settings on IO, here the test's own scheduler, or a real thread's timing decides the run
        mockIoDispatcher(StandardTestDispatcher(testScheduler))
        try {
            preferences.chunkSize().set(1)
            val service = service(ChapterTranslator(this, storage, glossary, EchoedAnswers { null }, PaidRequests()))
            val held = CompletableDeferred<Unit>()
            engine.gate = held
            val export = launch {
                val _ = service.translate(chapter, html("<p>가</p><p>나</p><p>다</p>"), Consent.FREE) { true }
            }
            runCurrent()
            val sentBefore = engine.requests.size

            val _ = when (verb) {
                "Delete translation" -> service.forgetTranslated(listOf(translatedChapter(novel, chapter)))
                else -> service.renew(listOf(translatedChapter(novel, chapter)))
            }
            engine.gate = null
            held.complete(Unit)
            export.join()

            sentBefore shouldBe 1
            engine.requests.size - sentBefore shouldBe 0
        } finally {
            resetIoDispatcher()
        }
    }

    // Its first chunk's answer reached the cache, though no file yet, so only a new epoch makes it miss
    @Test
    fun `a chapter deleted while its first translation runs is sent whole when translated again`() = runTest {
        mockIoDispatcher(StandardTestDispatcher(testScheduler))
        try {
            preferences.chunkSize().set(1)
            val service = service(ChapterTranslator(this, storage, glossary, EchoedAnswers { null }, PaidRequests()))
            val held = CompletableDeferred<Unit>()
            engine.stop = { engine.gate = held }
            val first = launch { val _ = service.translate(chapter, html("<p>가</p><p>나</p>"), Consent.FREE) { true } }
            runCurrent()
            val _ = service.forgetTranslated(listOf(translatedChapter(novel, chapter)))
            engine.stop = {}
            engine.gate = null
            held.complete(Unit)
            first.join()
            engine.requests.clear()

            val _ = service.translate(chapter, html("<p>가</p><p>나</p>"), Consent.FREE) { true }

            engine.requests.flatten() shouldContain "가"
        } finally {
            resetIoDispatcher()
        }
    }

    // A local move into this series recorded where the chapter's answers were keyed, which its plan keys them by
    @Test
    fun `a chapter carried in from another series is planned keyed as the series it left`() = runTest {
        settings.stored[1] = EntryTranslationSettings(chapterKeyedAs = mapOf(chapter.url to "/old"))

        val spec = (service().plan(chapter, html("<p>가</p>")) as ChapterTranslationService.Planned.Job).spec

        spec.keyedAs shouldBe "/old"
    }

    // Answers are keyed by what was sent, so another chapter of the same text stores the same key again: the chapter
    // translated again asks anew, while one deleted takes it like any chapter, never left reading its own answers only
    @ParameterizedTest(name = "{0}: asked {1}")
    @CsvSource("Delete translation, false", "Translate again, true")
    fun `a chapter translated again asks anew for a paragraph another chapter stored, one deleted takes it`(
        verb: String,
        asked: Boolean,
    ) =
        runTest {
            val sibling = chapter.copy(id = 11L, url = "/d")
            val _ = translate(html("<p>가</p>"))
            when (verb) {
                "Delete translation" -> {
                    val _ = service().forgetTranslated(listOf(translatedChapter(novel, chapter)))
                }
                else -> service().renew(listOf(translatedChapter(novel, chapter)))
            }
            val _ = service().translate(sibling, html("<p>가</p>"), Consent.FREE) { true }
            engine.requests.clear()

            val _ = translate(html("<p>가</p>"))

            ("가" in engine.requests.flatten()) shouldBe asked
        }

    // A folder gone lists no units file, so the cache rows go by the chapter they were stored for, and the deleted
    // translation is not served from the cache and filed again
    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = ["Delete translation", "Translate again"])
    fun `a translation ended while its folder is gone is asked for again`(verb: String) = runTest {
        folder.lost = true
        val _ = translate()

        when (verb) {
            "Delete translation" -> {
                val _ = service().forgetTranslated(listOf(translatedChapter(novel, chapter)))
            }
            else -> service().renew(listOf(translatedChapter(novel, chapter)))
        }
        val _ = translate()

        engine.requests.size shouldBe 2
    }

    // An answer from before keys were made from what is sent, which only the cache holds, is found by its old key and
    // paid for nothing; once the chapter is translated again its old key is retired, so that answer is not found again
    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = ["Delete translation", "Translate again"])
    fun `an answer the cache kept under its old key is found once, and never after its chapter is ended`(verb: String) =
        runTest {
            folder.lost = true
            val spec = (service().plan(chapter, html("<p>가</p><p>나</p>")) as ChapterTranslationService.Planned.Job).spec
            rows.rows += spec.units.flatMap { listOf(it) + TranslationSegments.fallbackTexts(it) }
                .associate { ChapterTranslator.legacyKey(spec, it)!! to "old $it" }
            val _ = translate()
            val before = engine.requests.size

            when (verb) {
                "Delete translation" -> {
                    val _ = service().forgetTranslated(listOf(translatedChapter(novel, chapter)))
                }
                else -> service().renew(listOf(translatedChapter(novel, chapter)))
            }
            val _ = translate()

            (before to engine.requests.size) shouldBe (0 to 1)
        }

    // One never translated may still have old answers in the cache alone, from a run stopped before it kept a file, so its
    // old lookup is retired too; its series gains no folder
    @Test
    fun `Delete translation on a chapter never translated retires its old lookup and makes no folder`() = runTest {
        service().forgetTranslated(listOf(translatedChapter(novel, chapter))) shouldBe true

        settings.stored[novel.id]?.chapterEpochs.orEmpty() shouldBe
            mapOf(chapter.url to EntryTranslationSettingsRepository.RETIRED)
        epochs.kept shouldBe emptyMap()
    }

    @Test
    fun `a chapter the engine fails is translated by the backup engine, which the line names`() = runTest {
        engine.fail = true
        backup = Engine("Backup", cacheKey = "backup")

        translate().status shouldBe TranslationStatus.Translated("Backup", "ko", "en")
    }

    // A backup that took any part of its job from the main engine would be asked, and keyed, as no plan on it is
    @ParameterizedTest(name = "main reads a prompt {0}, backup {1}")
    @CsvSource("true, false", "false, true", "true, true")
    fun `a backup engine's job is the one a plan on that engine alone makes`(
        mainPrompt: Boolean,
        backupPrompt: Boolean,
    ) =
        runTest {
            engine.takesPrompt = mainPrompt
            preferences.engineChunkSize(10L).set(7)
            preferences.engineContext(10L).set(1)
            val second = Engine("Backup", cacheKey = "backup", id = 10L).apply { takesPrompt = backupPrompt }
            backup = second
            val withBackup = service().plan(chapter, html("<p>가</p>")) as ChapterTranslationService.Planned.Job
            selected = second
            backup = null

            val alone = service().plan(chapter, html("<p>가</p>")) as ChapterTranslationService.Planned.Job

            withBackup.spec.backup?.copy(stamp = 0) shouldBe alone.spec.copy(stamp = 0)
        }

    // Three paragraphs and the chapter's name, at one a request globally; an engine's own count wins over it
    @ParameterizedTest(name = "{0}")
    @CsvSource(
        delimiter = '|',
        textBlock = """
        the global count          | 0  | 0  | false | 1;1;1;1
        the engine's own          | 10 | 0  | false | 4
        the backup engine's own   | 0  | 10 | true  | 4""",
    )
    fun `a request holds the paragraphs its engine's own count says, else the global count`(
        case: String,
        own: Int,
        backupOwn: Int,
        fails: Boolean,
        sizes: String,
    ) = runTest {
        preferences.chunkSize().set(1)
        preferences.engineChunkSize(9L).set(own)
        preferences.engineChunkSize(10L).set(backupOwn)
        val second = Engine("Backup", cacheKey = "backup", id = 10L)
        backup = second.takeIf { fails }
        engine.fail = fails

        val _ = translate(NovelChapterContent("<p>가</p><p>나</p><p>다</p>", isPlainText = false))

        (if (fails) second else engine).requests.map { it.size }.joinToString(";") shouldBe sizes
    }

    @ParameterizedTest(name = "own {0}: {1}")
    @CsvSource("-1, 0;0;0;0", "2, 0;1;2;2")
    fun `a request carries the earlier paragraphs its engine's own count says, else the global count`(
        own: Int,
        sent: String,
    ) = runTest {
        preferences.chunkSize().set(1)
        preferences.contextParagraphs().set(0)
        preferences.engineContext(9L).set(own)

        val _ = translate(NovelChapterContent("<p>가</p><p>나</p><p>다</p>", isPlainText = false))

        engine.contexts.joinToString(";") shouldBe sent
    }

    @Test
    fun `an edited prompt sends a stored chapter to the engine again`() = runTest {
        val _ = translate()

        preferences.prompts().set(
            preferences.prompts().get().map {
                if (it.id ==
                    TranslationPrompt.TRANSLATE
                ) {
                    it.copy(text = "Be terse.")
                } else {
                    it
                }
            },
        )
        val _ = translate()

        engine.prompts shouldBe listOf(TranslationPrompt.TRANSLATE_TEXT, "Be terse.")
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("changes")
    fun `a change moves a novel's settings version only when it decides that novel's answers`(change: Change) =
        runTest {
            // The setup is built on IO, here the test's own scheduler
            mockIoDispatcher(StandardTestDispatcher(testScheduler))
            try {
                val service = service()
                runCurrent()
                val before = service.settingsVersion(EntryId.Novel(1))

                change.apply(changes(service))
                runCurrent()

                service.settingsVersion(EntryId.Novel(1)) shouldBe before + change.moves
            } finally {
                resetIoDispatcher()
            }
        }

    @ParameterizedTest(name = "{0}")
    @MethodSource("changes")
    fun `a change replans the chapters it reaches, and nothing replans for a change that decides nothing`(
        change: Change,
    ) = runTest {
        mockIoDispatcher(StandardTestDispatcher(testScheduler))
        try {
            val service = service()
            val replans = mutableListOf<Replan>()
            val watching = launch { service.replans.collect { replans += it } }
            runCurrent()

            change.apply(changes(service))
            runCurrent()
            watching.cancel()

            replans.toSet() shouldBe change.replans
        } finally {
            resetIoDispatcher()
        }
    }

    private fun changes(service: ChapterTranslationService) = Changes(
        service,
        preferences,
        glossary,
        select = { selected = it },
        charge = { engine.requiresApiKey = true },
        landModel = { modelsChanged.emit(Unit) },
        movePageModels = { pageModels.value = ModelsState.DOWNLOADING },
        finishChapter = { service.translate(chapter, html("<p>가</p>"), consent = Consent.FREE) { true } },
    ) { engine.cacheKey = it }

    // What read aloud's ask shows: a backup is agreed to with the main engine, and off has no engine to name
    @ParameterizedTest(name = "translation on {0}, engine charges {1}, backup charges {2}: asks as {3}")
    @CsvSource(
        nullValues = ["null"],
        value = [
            "true, false, false, null",
            "true, true, false, Engine",
            "true, false, true, Backup",
            "true, true, true, Engine + Backup",
            "false, true, true, null",
        ],
    )
    fun `an ask names every engine that would charge for a chapter`(
        on: Boolean,
        charges: Boolean,
        backupCharges: Boolean,
        named: String?,
    ) = runTest {
        preferences.enabled().set(on)
        engine.requiresApiKey = charges
        backup = Engine("Backup", cacheKey = "backup", id = 10L).apply { requiresApiKey = backupCharges }

        val billing = service().billing

        (billing?.engine to billing?.payees) shouldBe (named to service().payeesNow)
    }

    // A reader's may-translate taken while off must not become permission to pay once the switch comes on
    // Off bills on no engine's payee, so a reader's ask taken while off agrees to no engine the switch later brings
    @ParameterizedTest(name = "translation on {0}, engine charges {1}: billed by {2}")
    @CsvSource(nullValues = ["null"], value = ["true, false, null", "true, true, Engine", "false, false, ''"])
    fun `a chapter is billed by the engine that charges, and by no engine's payee while translation is off`(
        on: Boolean,
        charges: Boolean,
        billing: String?,
    ) = runTest {
        preferences.enabled().set(on)
        engine.requiresApiKey = charges
        val payee = mapOf("Engine" to Spending.payee(engine), "" to "")

        service().payees shouldBe billing?.let { Payees(payee.getValue(it)) }
    }

    @ParameterizedTest(name = "engine reads a prompt {0}: menu {1}")
    @CsvSource("true, true", "false, false")
    fun `Improve English is offered only where the engine reads a prompt, manga as novels`(
        prompted: Boolean,
        offered: Boolean,
    ) = runTest {
        mockIoDispatcher(StandardTestDispatcher(testScheduler))
        try {
            engine.takesPrompt = prompted

            val menu = service().improveEnglish(EntryId.Manga(5), "/c", group = null)

            (menu != null) shouldBe offered
        } finally {
            resetIoDispatcher()
        }
    }

    @Test
    fun `a series' prompt and its Improve English wording are each set without the other`() = runTest {
        val series = EntryId.Manga(5)
        val service = service()

        service.setPrompt(series, "translating")
        service.setImprove(series, on = true, wording = TranslationPrompt.POLISH)
        val afterImprove = settings.stored(StoredType.MANGA).getValue(5L)
        service.setPrompt(series, "other")
        val afterPrompt = settings.stored(StoredType.MANGA).getValue(5L)

        (afterImprove.promptId to afterImprove.improvePromptId) shouldBe ("translating" to TranslationPrompt.POLISH)
        (afterPrompt.promptId to afterPrompt.improvePromptId) shouldBe ("other" to TranslationPrompt.POLISH)
    }

    @Test
    fun `a series set back to the global Improve English from a reader follows the global wording too`() = runTest {
        val series = EntryId.Manga(5)
        val service = service()
        service.setImprove(series, on = true, wording = TranslationPrompt.POLISH)

        service.setImproveEnglish(series, ImproveEnglish.Scope.Series, null)

        settings.stored(StoredType.MANGA)[5L]?.improvePromptId shouldBe null
    }

    // In declaration order whatever order they were picked in, and empty for none, which is not following the global
    @ParameterizedTest(name = "{0}: [{1}]")
    @CsvSource(nullValues = ["null"], value = ["'SFX,SPEECH', 'SPEECH,SFX'", "'', ''", "null, null"])
    fun `a manga series' own page kinds are stored by name`(picked: String?, stored: String?) = runTest {
        val kinds = picked?.split(',')?.filter { it.isNotEmpty() }?.map(RegionKind::valueOf)?.toSet()

        service().setPageKinds(EntryId.Manga(5), kinds)

        settings.stored(StoredType.MANGA).getValue(5L).pageKinds shouldBe stored
    }

    @Test
    fun `an engine that reads no prompt is sent none`() = runTest {
        engine.takesPrompt = false

        val _ = translate()

        engine.prompts shouldBe listOf(null)
    }

    @Test
    fun `a translation carries the tone picked, and a rewrite keeps its own wording`() = runTest {
        preferences.promptTone().set("formal")
        sourceLanguage = "en"
        val grouped = chapter.copy(scanlator = "Group")
        settings.setGroupFix(StoredType.NOVELS, novel.id, "Group", true)
        settings.setImprovePrompt(StoredType.NOVELS, novel.id, TranslationPrompt.POLISH)

        sourceLanguage = "ko"
        val _ = translate()
        sourceLanguage = "en"
        val _ = service().translate(grouped, html("<p>He go home.</p>"), consent = Consent.FREE) { true }

        engine.prompts shouldBe
            listOf(
                TranslationPrompt.TRANSLATE_TEXT + "\n- Write in formal language, even where the original is casual",
                TranslationPrompt.POLISH_TEXT,
            )
    }

    @Test
    fun `a chapter in the target language whose group is improved is rewritten with the novel's wording`() = runTest {
        sourceLanguage = "en"
        val grouped = chapter.copy(scanlator = "Group")
        settings.setGroupFix(StoredType.NOVELS, novel.id, "Group", true)
        settings.setImprovePrompt(StoredType.NOVELS, novel.id, TranslationPrompt.POLISH)

        val status = service().translate(grouped, html("<p>He go home.</p>"), consent = Consent.FREE) { true }.status

        (status to engine.prompts.last()) shouldBe
            (TranslationStatus.Polished("Engine") to TranslationPrompt.POLISH_TEXT)
    }

    @Test
    fun `a chapter with nothing answered but a line of sound marks shows its original, no part translated`() = runTest {
        sourceLanguage = "ja"
        engine.fail = true

        val shown = translate(html("<p>行く</p><p>「……っ！」</p>"))

        (shown.content.text to shown.answeredBy) shouldBe ("<p>行く</p><p>「……っ！」</p>" to null)
        shown.status shouldBe
            TranslationStatus.Original(Reason.ENGINE_FAILED, TranslationResult.ErrorCode.NETWORK_ERROR)
    }

    // Its name was answered, as one kept from its list is, but no line of it reads translated
    @Test
    fun `a chapter with only its name and a line of sound marks answered is not called partly translated`() = runTest {
        sourceLanguage = "ja"
        engine.blanks = setOf("行く")

        val shown = translate(html("<p>行く</p><p>「……っ！」</p>"))

        shown.title shouldBe "EN Chapter"
        shown.status shouldBe TranslationStatus.Original(Reason.INCOMPLETE)
    }

    // A failed entry is tried again into the language read now, which an export pinned to another does not finish
    @ParameterizedTest(name = "into {0}: told {1}")
    @CsvSource("en, 1", "es, 0")
    fun `a chapter made whole is told to the queue only in the language read now`(to: String, told: Int) = runTest {
        val service = service()
        val whole = mutableListOf<ChapterKey>()
        backgroundScope.launch { service.whole.collect { whole += it } }
        runCurrent()

        val _ = service.translateInto(to, chapter, html("<p>가</p>"), Consent.FREE) { true }
        runCurrent()

        whole shouldBe List(told) { ChapterKey(StoredType.NOVELS, chapter.id) }
    }

    @Test
    fun `Translate chapter names separately asks again for a name a model kept beside its text`() = runTest {
        engine.keepsTitlesWhileLearning = true
        val kept = translate().title

        preferences.translateChapterNames().set(true)

        (kept to translate().title) shouldBe (null to "EN Chapter")
    }

    @Test
    fun `a rewrite keeps the chapter's name in its own request, Translate chapter names separately or not`() = runTest {
        preferences.translateChapterNames().set(true)
        sourceLanguage = "en"
        settings.setFixEnglish(StoredType.NOVELS, novel.id, true)

        val title = translate(html("<p>He go home.</p>")).title

        (title to engine.requests) shouldBe ("EN Chapter" to listOf(listOf("He go home.", "Chapter")))
    }

    @Test
    fun `a chapter the engine left a paragraph of blank shows the rest translated, said not to be whole`() = runTest {
        engine.blanks = setOf("나")

        val result = translate()

        result.status shouldBe TranslationStatus.Original(Reason.INCOMPLETE, partly = true)
        result.content.text shouldContain "EN 가"
    }

    @Test
    fun `read aloud speaks a chapter in the language most of it is shown in`() = runTest {
        engine.blanks = setOf("나")

        val spoken = listOf("<p>가</p><p>나</p>", "<p>가</p><p>나</p><p>다</p>").map {
            translate(html(it)).status.spokenLanguage
        }

        spoken shouldBe listOf(null, "en")
    }

    @ParameterizedTest(name = "names apart {0}, named \"{1}\"")
    @CsvSource("false, Chapter", "true, Chapter", "true, ' Chapter  '", "false, ' Chapter  '")
    fun `a chapter that opens with its own heading sends the heading last`(apart: Boolean, name: String) = runTest {
        preferences.translateChapterNames().set(apart)

        service().translate(chapter.copy(name = name), html("<h1>Chapter</h1><p>가</p><p>나</p>"), Consent.FREE) { true }

        engine.requests.first() shouldBe listOf("가", "나", "Chapter")
    }

    @Test
    fun `the chapter's name is translated with its text`() = runTest {
        translate().title shouldBe "EN Chapter"
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("nameRequests")
    fun `a chapter's name goes with its text, or with Translate chapter names on alone, asking for no names`(
        names: NameRequests,
    ) = runTest {
        preferences.translateChapterNames().set(names.apart)

        val title = translate().title

        (engine.requests to engine.learning) shouldBe (names.requests to names.learning)
        title shouldBe "EN Chapter"
    }

    // A name is sent as a line of the chapter is, so one with stray spaces is asked for and keyed as its line
    @ParameterizedTest(name = "{0}")
    @MethodSource("nameRequests")
    fun `a chapter's name with stray spaces goes out as its line and comes back as its title`(names: NameRequests) =
        runTest {
            preferences.translateChapterNames().set(names.apart)

            val title = service().translate(chapter.copy(name = " Chapter  "), html("<p>가</p><p>나</p>"), Consent.FREE) {
                true
            }.title

            engine.requests shouldBe names.requests
            title shouldBe "EN Chapter"
        }

    class NameRequests(val apart: Boolean, val requests: List<List<String>>, val learning: List<Boolean>) {
        override fun toString() = if (apart) "names apart" else "names with the text"
    }

    @Test
    fun `a novel chapter goes through the run, which marks it finished with its name`() = runTest {
        val _ = translate()

        folder.finished shouldBe mapOf(chapter.id to "EN Chapter")
    }

    @Test
    fun `a manga's own glossary term moves that manga's settings version`() = runTest {
        val service = service()
        runCurrent()
        val before = service.settingsVersion(EntryId.Manga(1))

        glossary.put(StoredType.MANGA, 1, term)
        runCurrent()

        service.settingsVersion(EntryId.Manga(1)) shouldBe before + 1
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = ["switch", "reader", "bubbles", "font", "checks"])
    fun `a page setting moves a manga's settings version and leaves a novel's`(setting: String) = runTest {
        // The setup is built on IO, here the test's own scheduler
        mockIoDispatcher(StandardTestDispatcher(testScheduler))
        try {
            // An engine reads the pages, so who finds the bubbles and Check readings decide them
            if (setting != "reader") preferences.pageReader().set(TranslationPreferences.PAGE_READER_AI)
            val service = service()
            runCurrent()
            val before = service.settingsVersion(EntryId.Novel(1)) to service.settingsVersion(EntryId.Manga(1))

            when (setting) {
                "switch" -> preferences.translateMangaPages().set(true)
                "reader" -> preferences.pageReader().set(TranslationPreferences.PAGE_READER_AI)
                "bubbles" -> preferences.pageBubbles().set(TranslationPreferences.BUBBLES_PHONE)
                "font" -> preferences.letteringFont().set("Serif.ttf")
                else -> preferences.pageCheckReadings().set(true)
            }
            runCurrent()

            (service.settingsVersion(EntryId.Novel(1)) to service.settingsVersion(EntryId.Manga(1))) shouldBe
                (before.first to before.second + 1)
        } finally {
            resetIoDispatcher()
        }
    }

    @Test
    fun `Check readings' models landing is no page setting, so a later unrelated write keeps a manga's version`() =
        runTest {
            mockIoDispatcher(StandardTestDispatcher(testScheduler))
            try {
                preferences.pageReader().set(TranslationPreferences.PAGE_READER_AI)
                preferences.pageCheckReadings().set(true)
                val service = service()
                runCurrent()
                val before = service.settingsVersion(EntryId.Manga(1))

                modelsHere = true
                preferences.requestDelayMs().set(2_000)
                runCurrent()

                service.settingsVersion(EntryId.Manga(1)) shouldBe before
            } finally {
                resetIoDispatcher()
            }
        }

    class Changes(
        val service: ChapterTranslationService,
        val preferences: TranslationPreferences,
        val glossary: FakeGlossaryRepository,
        val select: (TranslationEngine?) -> Unit,
        val charge: () -> Unit,
        val landModel: suspend () -> Unit,
        val movePageModels: () -> Unit,
        val finishChapter: suspend () -> Unit,
        val setEngineKey: (String) -> Unit,
    )

    /** [moves]: how far it moves novel 1's settings version; [replans]: the chapters it plans again. */
    class Change(
        private val name: String,
        val moves: Long,
        val replans: Set<Replan>,
        val apply: suspend Changes.() -> Unit,
    ) {
        override fun toString() = name
    }

    // This novel is the second member, whose own spelling is "Leon"
    private suspend fun merged(own: GlossaryTerm = learned("Leon")) {
        glossary.stored[StoredType.NOVELS to 1L] = listOf(own)
        spellings.members = listOf(
            EntryId.Novel(2) to listOf(learned("Reon")),
            EntryId.Novel(1) to listOf(own),
        )
    }

    private fun learned(target: String) = GlossaryTerm("레온", target, learned = true, language = "en")

    private fun NovelChapterTranslation.Translation.shown() = title to Jsoup.parse(content.text).text()

    @Test
    fun `a chapter kept before a merge shows the series' spelling and its own again after, asking nothing`() = runTest {
        glossary.stored[StoredType.NOVELS to 1L] = listOf(learned("Leon"))
        val row = chapter.copy(name = "레온 Leon")
        suspend fun read() = service().translate(row, html("<p>나 레온 Leon</p>"), Consent.FREE) { true }.shown()
        val before = read()
        val asked = engine.requests.size
        val kept = rows.rows.toMap()

        merged()
        val during = read()
        spellings.members = emptyList()
        val after = read()

        assertSoftly {
            before shouldBe ("EN 레온 Leon" to "EN 나 레온 Leon")
            during shouldBe ("EN 레온 Reon" to "EN 나 레온 Reon")
            after shouldBe before
            engine.requests.size shouldBe asked
            rows.rows.toMap() shouldBe kept
        }
    }

    @Test
    fun `a chapter first translated in a merged series is kept as the engine spelled it`() = runTest {
        merged()

        val shown = translate(html("<p>나 레온 Leon</p>")).shown().second

        shown shouldBe "EN 나 레온 Reon"
        rows.rows.values.filter { "나" in it } shouldBe listOf("EN 나 레온 Leon")
    }

    // An export pins its language as it begins, and the user may read in another meanwhile
    @Test
    fun `work pinned to a language takes the names learned for it, not for the one read in`() = runTest {
        fun spanish(target: String) = learned(target).copy(language = "es")
        glossary.stored[StoredType.NOVELS to 1L] = listOf(spanish("León"))
        spellings.members = listOf(
            EntryId.Novel(2) to listOf(learned("Reon"), spanish("Reón")),
            EntryId.Novel(1) to glossary.terms(StoredType.NOVELS, 1),
        )

        val shown = service().translateInto("es", chapter, html("<p>나 레온 León</p>"), Consent.FREE) { true }.shown()

        shown.second shouldBe "EN 나 레온 Reón"
        engine.terms.last().map { it.second } shouldBe listOf("Reón")
    }

    @Test
    fun `each paragraph is respelled by its own original`() = runTest {
        merged()

        translate(html("<p>나 레온 Leon</p><p>다 Leon</p>")).shown().second shouldBe "EN 나 레온 Reon EN 다 Leon"
    }

    @ParameterizedTest(name = "the member's own set by the user {0}: listed {1}")
    @CsvSource("false, Reon", "true, Leon")
    fun `a request lists a learned name as the series spells it, the user's own as it is`(
        isUsers: Boolean,
        listed: String,
    ) = runTest {
        merged()
        if (isUsers) {
            glossary.stored[StoredType.NOVELS to 1L] =
                listOf(GlossaryTerm("레온", "Leon", uses = GlossaryUses.KEEP or GlossaryUses.SWAP))
        }

        val _ = translate(html("<p>나 레온</p>"))

        engine.terms.last().map { it.second } shouldBe listOf(listed)
    }

    @Test
    fun `a novel already in the target language keeps its spelling`() = runTest {
        sourceLanguage = "en"
        merged()

        translate(html("<p>Leon left.</p>")).shown().second shouldBe "Leon left."
    }

    @Test
    fun `a corrected name replans every member of the series`() = runTest {
        merged()
        val replans = mutableListOf<Replan>()
        val service = service()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { service.replans.toList(replans) }

        glossary.put(StoredType.NOVELS, 1, GlossaryTerm("레온", "Leo"))

        replans.single().let { it.reaches(EntryId.Novel(2)) to it.reaches(EntryId.Novel(3)) } shouldBe (true to false)
    }

    companion object {
        private val term = GlossaryTerm("레온", "Leon")

        @JvmStatic
        fun nameRequests() = listOf(
            NameRequests(false, listOf(listOf("가", "나", "Chapter")), listOf(true)),
            NameRequests(true, listOf(listOf("가", "나"), listOf("Chapter")), listOf(true, false)),
        )

        private val all = setOf(Replan.All)
        private val novel1 = setOf(Replan.Series(EntryId.Novel(1)))
        private val novel2 = setOf(Replan.Series(EntryId.Novel(2)))
        private val manga = setOf(Replan.Type(StoredType.MANGA))

        private fun novelChapter(id: Long) = TranslatedSeries.novel(id, "src", "/n").chapter(id, "C", "/c")

        private val novelRows = mockk<NovelRepository> {
            coEvery { setViewerFlags(any(), any(), any()) } returns true
        }

        private fun ended(id: Long) = Replan.Ended(setOf(ChapterKey(StoredType.NOVELS, id)))

        @JvmStatic
        fun changes() = listOf(
            Change("the target language", 1, all) { preferences.targetLanguage().set("de") },
            Change("the global prompt", 1, all) { preferences.promptId().set("mine") },
            // It reaches the chapters it names, never every chapter of their series
            Change("Translate again", 0, setOf(ended(1))) { service.renew(listOf(novelChapter(1))) },
            Change("a glossary term", 1, novel1) { glossary.put(StoredType.NOVELS, 1, term) },
            Change("another novel's Translate again", 0, setOf(ended(2))) { service.renew(listOf(novelChapter(2))) },
            Change("another novel's glossary term", 0, novel2) { glossary.put(StoredType.NOVELS, 2, term) },
            Change("a manga's glossary term", 0, setOf(Replan.Series(EntryId.Manga(1)))) {
                glossary.put(StoredType.MANGA, 1, term)
            },
            Change("the novel's own switch", 1, novel1) {
                SetNovelViewerFlags(novelRows).awaitSetTranslation(1, false)
            },
            Change("another novel's own switch", 0, novel2) {
                SetNovelViewerFlags(novelRows).awaitSetTranslation(2, false)
            },
            // Manga's switch announces as a novel's does, or its running chapter would go on paying
            Change("a manga's own switch", 0, setOf(Replan.Series(EntryId.Manga(1)))) {
                SetMangaViewerFlags(
                    mockk { coEvery { setViewerFlags(any(), any(), any()) } returns true },
                ).awaitSetTranslation(1, false)
            },
            Change("the selected engine's model", 1, all) {
                setEngineKey("9:other")
                preferences.aiModel("OPENAI").set("other")
            },
            Change("a model setting that leaves the engine's answers as they were", 0, emptySet()) {
                preferences.aiModel("OPENAI").set("other")
            },
            // A key is on no list of settings: the engine it sets up or takes away is what changes
            Change("an API key that takes the engine away", 1, all) {
                select(null)
                preferences.deepLApiKey().set("")
            },
            Change("a setting that decides no answer", 0, emptySet()) { preferences.requestDelayMs().set(2_000) },
            Change("a page setting", 0, manga) { preferences.letteringFont().set("Serif.ttf") },
            // It decides only pages read later; a running chapter restarted would ask for its crops anew and pay twice
            Change("Find text", 0, emptySet()) { preferences.pageFindText().set(TranslationPreferences.MORE) },
            Change("a manga's own page kinds", 0, setOf(Replan.Series(EntryId.Manga(1)))) {
                service.setPageKinds(EntryId.Manga(1), setOf(RegionKind.SPEECH))
            },
            // Charging decides no answer, so a key that makes the engine charge restarts no running chapter; every
            // chapter is planned again by its ask rule all the same
            Change("a key that makes the engine charge", 0, setOf(Replan.Readiness)) {
                charge()
                preferences.deepLApiKey().set("key")
            },
            // A model decides no answer either, so neither restarts a running chapter
            Change("a language model landing or failing", 0, setOf(Replan.Readiness)) { landModel() },
            // Titles decide browse and details pages, never a chapter's answers
            Change("Translate titles", 0, emptySet()) { preferences.translateTitles().set(true) },
            Change("the page models' download moving on", 0, manga) { movePageModels() },
            // A chapter finishing changes no plan; only a reader showing it short of translated draws it again
            Change("a chapter translated whole", 0, setOf(Replan.Finished(ChapterKey(StoredType.NOVELS, 10)))) {
                finishChapter()
            },
        )
    }

    @ParameterizedTest(name = "uses {0}: {1}")
    @CsvSource(", Leon met Reonard.", "1, Reon met Reonard.", "4, Leon met Reonard.")
    fun `a novel already in the target language shows the names that apply to it respelled, with no call`(
        uses: Int?,
        shown: String,
    ) = runTest {
        sourceLanguage = "en"
        glossary.put(StoredType.NOVELS, 1, GlossaryTerm("Reon", "Leon", uses = uses))

        val result = translate(html("<p>Reon met Reonard.</p>"))

        (result.status to Jsoup.parse(result.content.text).text()) shouldBe (TranslationStatus.AsWritten to shown)
        engine.requests.shouldBeEmpty()
    }

    @ParameterizedTest(name = "uses {0}: sent {1}")
    @CsvSource(", Gana", "4, 가나")
    fun `a name swapped in before translating only while it applies there`(uses: Int?, sent: String) = runTest {
        glossary.put(StoredType.NOVELS, 1, GlossaryTerm("가나", "Gana", uses = uses))

        translate(html("<p>가나</p>"))

        engine.requests.flatten() shouldContain sent
    }

    @Test
    fun `an improved chapter learns no names and keeps a kept name as written in English`() = runTest {
        sourceLanguage = "en"
        settings.setFixEnglish(StoredType.NOVELS, novel.id, true)
        glossary.put(StoredType.NOVELS, 1, GlossaryTerm("レオン", "Leon", uses = GlossaryUses.KEEP))

        val _ = translate(html("<p>He met Leon.</p>"))

        (engine.learning.last() to engine.terms.last()) shouldBe (false to listOf("Leon" to "Leon"))
    }

    @Test
    fun `an improved chapter still shows the names set for text in the reading language`() = runTest {
        sourceLanguage = "en"
        settings.setFixEnglish(StoredType.NOVELS, novel.id, true)
        glossary.put(StoredType.NOVELS, 1, GlossaryTerm("Reon", "Leon", uses = GlossaryUses.SHOWN))

        val result = translate(html("<p>He met Reon.</p>"))

        (result.status to Jsoup.parse(result.content.text).text()) shouldBe
            (TranslationStatus.Polished("Engine") to "EN He met Leon.")
    }
}
