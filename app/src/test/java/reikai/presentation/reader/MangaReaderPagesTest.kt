@file:OptIn(EngineTransport::class)

package reikai.presentation.reader

import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.ui.reader.loader.PageLoader
import eu.kanade.tachiyomi.ui.reader.model.ReaderChapter
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.MethodSource
import org.junit.jupiter.params.provider.ValueSource
import reikai.domain.db.PassThroughTransactions
import reikai.domain.entry.EntryId
import reikai.domain.library.StoredType
import reikai.domain.translate.CachedChapter
import reikai.domain.translate.FakeEntryTranslationSettings
import reikai.domain.translate.FakeEpochFiles
import reikai.domain.translate.FakeGlossaryRepository
import reikai.domain.translate.NoPendingCarries
import reikai.domain.translate.TranslationCacheRepository
import reikai.domain.translate.TranslationFilesStub
import reikai.domain.translate.TranslationPreferences
import reikai.presentation.recents.EmittingPreferenceStore
import reikai.translate.Answered
import reikai.translate.AskedChapters
import reikai.translate.ChapterJobSpec
import reikai.translate.ChapterKey
import reikai.translate.ChapterNameTranslation
import reikai.translate.ChapterTranslationResult
import reikai.translate.ChapterTranslator
import reikai.translate.EchoedAnswers
import reikai.translate.FakeSpellings
import reikai.translate.KeptPage
import reikai.translate.ModelsState
import reikai.translate.PageWrite
import reikai.translate.PaidRequests
import reikai.translate.PartRead
import reikai.translate.PartResult
import reikai.translate.Payees
import reikai.translate.QueueEntry
import reikai.translate.Replan
import reikai.translate.RunPlan
import reikai.translate.SeriesTranslationSettings
import reikai.translate.SourceHold
import reikai.translate.SpendGate
import reikai.translate.Stopped
import reikai.translate.TapAsk
import reikai.translate.TranslatedChapter
import reikai.translate.TranslationFiles
import reikai.translate.TranslationPlanning
import reikai.translate.TranslationQueue
import reikai.translate.TranslationQueueStore
import reikai.translate.TranslationRun
import reikai.translate.TranslationStatus
import reikai.translate.TranslationStorage
import reikai.translate.TranslationSubject
import reikai.translate.engine.EngineSelection
import reikai.translate.engine.EngineTransport
import reikai.translate.engine.Spending
import reikai.translate.engine.TagHandling
import reikai.translate.engine.TranslationEngine
import reikai.translate.engine.TranslationRequest
import reikai.translate.engine.TranslationResult
import reikai.translate.engine.TranslationResult.ErrorCode
import reikai.translate.page.DevicePages
import reikai.translate.page.MangaPageTranslator
import reikai.translate.page.MangaPart
import reikai.translate.page.Neighbour
import reikai.translate.page.PageMarks
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.manga.model.Manga

/**
 * A manga chapter's pages run through the shared run as the reader loads them, over a fake subject standing in for
 * the page machinery: each page kept in [kept] is drawn at once, any other is drawn by the run as `9, index`.
 */
class MangaReaderPagesTest {

    private class Engine : TranslationEngine {
        override val id = 9L
        override val name = "Engine"
        override val requiresApiKey = false
        override val isOffline = true
        override val tags = TagHandling.AS_WRITTEN
        override val cacheKey = "engine"

        override suspend fun translate(request: TranslationRequest) =
            TranslationResult.Success(request.texts.map { "EN $it" })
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

    private class Folder : TranslationFilesStub() {
        val finished = mutableListOf<String?>()
        var pagesKept = 0
        private val recorded = mutableSetOf<Long>()
        var unreadable = false
        override suspend fun read(chapter: TranslatedChapter, to: String) =
            emptyMap<String, String>().takeUnless { unreadable }
        override suspend fun write(chapter: TranslatedChapter, to: String, entries: Map<String, String>) = true

        override suspend fun writePage(
            chapter: TranslatedChapter,
            to: String,
            index: Int,
            key: String,
            bytes: ByteArray,
            isCurrent: () -> Boolean,
        ) = if (isCurrent()) PageWrite.KEPT.also { pagesKept++ } else PageWrite.SUPERSEDED

        // As the folder does, a chapter already recorded is not recorded again
        override suspend fun finish(chapter: TranslatedChapter, to: String, name: String?): Boolean {
            if (!recorded.add(chapter.chapterId)) return false
            finished += name
            return true
        }
    }

    private val engine = Engine()
    private val folder = Folder()
    private val storage = TranslationStorage(Cache(), folder, NoPendingCarries)
    private val glossary = FakeGlossaryRepository()
    private val preferences = TranslationPreferences(EmittingPreferenceStore()).apply {
        enabled().set(true)
        targetLanguage().set("en")
    }
    private val chapterKey = TranslatedChapter(EntryId.Manga(1), 7, "2", "T", "C", "/c")
    private val run = MangaPageTranslator.Plan.Run(
        chapterKey,
        "ja",
        "en",
        "Engine",
        "",
        "decision",
        ChapterJobSpec(chapterKey, emptyList(), engine, engine.cacheKey, "ja", "en"),
    )
    private val changes = MutableSharedFlow<Replan>()

    // Whether the chapters are recorded translated whole
    private var recordedWhole = false

    // The chapters a tap queued, as the queue holds them
    private val queuedAsks = MutableStateFlow(emptyMap<ChapterKey, TapAsk>())

    // The pages already kept, and the reads still to come back, which hold the run until they complete
    private var kept = mapOf<Int, ByteArray>()

    // The pages a run drew, which its folder keeps from then on
    private val written = mutableMapOf<Int, ByteArray>()

    // The pages held before Translate again, and pages a run shows without counting them kept
    private var previous = mapOf<Int, ByteArray>()
    private var previousUnreadable = false
    private var unfinished = mapOf<Int, ByteArray>()

    // Holds each read of a kept file until it completes
    private var keptReads: CompletableDeferred<Unit>? = null

    // Holds the run's look-up of every page but the first until it completes
    private var keptLookUps: CompletableDeferred<Unit>? = null

    // Whether nothing can store a page's answer, as the phone is full
    private var full = false

    // Pages whose free redraw from their record fails, though asked of no engine
    private var redrawFails: ErrorCode? = null
    private var reads: CompletableDeferred<Unit>? = null

    // The first page whose read [reads] holds
    private var readsHeldFrom = 0

    // Holds the draw of the page of this index until it completes
    private var draws: Pair<Int, CompletableDeferred<Unit>>? = null

    // The runs the reader last built sends its chapters through
    private lateinit var runs: TranslationRun

    // Run once a page's file is written, before the page is shown
    private var betweenWriteAndShow: suspend (Int) -> Unit = {}

    // What each part's image read again came back as
    private val readAgain = mutableListOf<List<Byte>>()

    // A chapter's pages on the device, as translation opens them for itself; null for one only online
    private var onDevice: OwnLoader? = null
    private val devicePages = mockk<DevicePages> { coEvery { open(any(), any()) } answers { onDevice } }

    private class OwnLoader(
        private val image: Byte,
        override var isLocal: Boolean = true,
        private val count: Int = 1,
    ) : PageLoader() {
        // Each image taken, by its page
        val taken = mutableListOf<Int>()

        override suspend fun getPages() = List(count) { index ->
            ReaderPage(
                index,
                stream = {
                    taken += index
                    byteArrayOf(image).inputStream()
                },
            )
        }
    }
    private var failing: ErrorCode? = null

    // Why each page of this index fails, one run after another
    private var failingAt = emptyMap<Int, ErrorCode>()

    // What reads the pages' images, none unless a test names one
    private var readsImages: TranslationEngine? = null

    // Pages whose kept file the folder cannot read, and pages whose neighbour cannot be read
    private var keptUnreadable = emptySet<Int>()
    private var neighbourUnreadable = emptySet<Int>()

    // Pages a whole-page reader leaves a region of without English
    private var incomplete = emptySet<Int>()

    // The engines a page's answers came from, as its text job names them
    private var answeredBy = "Engine"
    private val partsMade = mutableListOf<Int>()

    // Subjects made, one per run started
    private var subjectsMade = 0

    private suspend fun stamped(plan: MangaPageTranslator.Plan) =
        (plan as? MangaPageTranslator.Plan.Run)?.let { it.copy(text = it.text.stamped(storage.planStamp())) } ?: plan

    // Whether the high quality renderer draws the pages
    private var highQuality = true
    private var rendererOn = false

    // An engine that started charging after its chapter was planned, as a key typed meanwhile makes it
    private var chargingNow = false

    // The engine a plan that charges names, and its payee, which a reader tap and the queue agree to
    private val chargingEngine = "Claude"
    private val chargingPayees = Payees(Spending.payee(Door(chargingEngine, chargesPerUse = true)))

    // Those that charge now, another engine's once a test picks one
    private var pickedPayees = chargingPayees

    private class Door(override val name: String, override val chargesPerUse: Boolean) : TranslationEngine {
        override val id = 1L
        override val requiresApiKey = false
        override val isOffline = false
        override val tags = TagHandling.NONE
        override suspend fun translate(request: TranslationRequest) = error("never asked")
    }

    private inner class Subject(
        val planned: MangaPageTranslator.Plan.Run,
        override val parts: Flow<MangaPart>,
        override val partCount: Int,
        val source: SourceHold,
        val shown: (Int, ByteArray) -> Unit,
        val failed: (ErrorCode?) -> Unit,
        val shownBefore: (Int, ByteArray) -> Unit,
    ) : TranslationSubject<MangaPart, Int> {
        override val plan = RunPlan(
            planned.text,
            inReadingLanguage = false,
            namesApart = true,
            key = planned.decision,
            reader = readsImages,
        )
        override fun partId(part: MangaPart) = "${part.index}"

        override fun hold() = source.take()

        override suspend fun kept(part: MangaPart): PartResult? {
            if (part.index > 0) keptLookUps?.await()
            if (part.index in keptUnreadable) return PartResult.Failed(ErrorCode.STORAGE_FAILED)
            redrawFails?.let { code ->
                failed(code)
                return PartResult.Failed(code)
            }
            val bytes = kept[part.index] ?: written[part.index]
            if (bytes == null) {
                previous[part.index]?.let { shownBefore(part.index, it) }
                return null
            }
            shown(part.index, bytes)
            return PartResult.Whole(emptyMap(), plan.engine)
        }

        override suspend fun read(parts: List<MangaPart>, gate: SpendGate): List<PartRead<Int>> {
            gate.check()
            // The door: the reader's engine, charging as planned or since, asked only as a caller agreed
            gate.check(Door(chargingEngine, chargingNow || planned.payees != null))
            if (parts.any { it.index >= readsHeldFrom }) reads?.await()
            parts.forEach { readAgain += it.read().toList() }
            if (full) gate.unstored()
            failing?.let { code ->
                failed(code)
                return parts.map { PartRead.Failed(code) }
            }
            parts.mapNotNull { failingAt[it.index] }.forEach(failed)
            return parts.map { part ->
                failingAt[part.index]?.let { PartRead.Failed(it) } ?: PartRead.Ok(part.index)
            }
        }

        override fun units(read: Int) = emptyList<String>()

        override suspend fun apply(parts: List<Answered<MangaPart, Int>>, gate: SpendGate) = parts.map {
            if (it.read in incomplete) {
                return@map PartResult.Partial(emptyMap(), ChapterTranslationResult.Reason.INCOMPLETE)
            }
            if (full) {
                shownBefore(it.read, byteArrayOf(9, it.read.toByte()))
                return@map PartResult.Failed(ErrorCode.STORAGE_FAILED)
            }
            unfinished[it.read]?.let { bytes ->
                shownBefore(it.read, bytes)
                failed(ErrorCode.UNKNOWN)
                return@map PartResult.Failed(ErrorCode.UNKNOWN)
            }
            // Kept by the storage's rule in the session its draw began in, as a page drawn is
            val session = storage.session()
            draws?.takeIf { (index) -> index == it.read }?.second?.await()
            val (stamp, bytes) = planned.text.stamp to byteArrayOf(9, it.read.toByte())
            val write = session.writePage(planned.chapter, "en", it.read, "k", stamp, planned.decision, bytes)
            if (write == PageWrite.SUPERSEDED) {
                return@map PartResult.Partial(emptyMap(), ChapterTranslationResult.Reason.SETTINGS_CHANGED)
            }
            written[it.read] = bytes
            betweenWriteAndShow(it.read)
            shown(it.read, written.getValue(it.read))
            PartResult.Whole(emptyMap(), answeredBy)
        }
    }

    // Where the page models stand; anything but READY leaves them missing
    private val models = MutableStateFlow(ModelsState.READY)

    private fun TestScope.translator(planned: MangaPageTranslator.Plan = run) =
        mockk<MangaPageTranslator> {
            // Each plan takes a stamp of its own, as a real one does, so two plans of one chapter are never the same object
            coEvery { plan(any(), any()) } coAnswers { stamped(planned) }
            every { modelsReady() } answers { models.value == ModelsState.READY }
            every { modelsState } returns models
            coEvery { keptPage(any(), any()) } answers {
                val index = secondArg<MangaPart>().index
                if (index in keptUnreadable) {
                    KeptPage.Unknown
                } else {
                    (kept[index] ?: written[index])?.let(KeptPage::of) ?: KeptPage.None
                }
            }
            coEvery { previousPage(any(), any()) } coAnswers {
                keptReads?.await()
                if (previousUnreadable) {
                    KeptPage.Unknown
                } else {
                    previous[secondArg<MangaPart>().index]?.let(KeptPage::of) ?: KeptPage.None
                }
            }
            coEvery { part(any(), any(), any(), any(), any()) } answers {
                if (secondArg<Int>() in neighbourUnreadable) error("the page beside cannot be read")
                partsMade += secondArg<Int>()
                MangaPart(secondArg(), "page", "k", "r", 1000, 1400, read = arg(3))
            }
            every { subject(any(), any(), any(), any(), any(), any(), any()) } answers {
                subjectsMade++
                Subject(firstArg(), secondArg(), thirdArg(), arg(3), arg(4), arg(5), arg(6))
            }
        }

    private fun TestScope.pages(
        translator: MangaPageTranslator,
        scope: CoroutineScope,
        queued: StateFlow<Map<ChapterKey, TapAsk>> = queuedAsks,
        appScope: CoroutineScope = this,
    ): MangaReaderPages {
        val translatorOfUnits =
            ChapterTranslator(this, storage, FakeSpellings(glossary), EchoedAnswers { null }, PaidRequests())
        val names = ChapterNameTranslation(
            preferences,
            TranslationPlanning(
                preferences,
                object : EngineSelection {
                    override fun selected() = engine
                },
                glossary,
                mockk(relaxed = true),
                FakeSpellings(),
            ),
            SeriesTranslationSettings(FakeEntryTranslationSettings(), FakeEpochFiles(), PassThroughTransactions),
            translatorOfUnits,
            storage,
            { null },
        )
        runs = TranslationRun(this, translatorOfUnits, storage, names)
        val asked = AskedChapters(StoredType.MANGA, queued, { pickedPayees }, storage.taps)
        // A chapter newly recorded whole arrives as the service sends it, beside the test's own changes
        val replans = merge(changes, runs.finished.map(Replan::Finished))
        return MangaReaderPages(
            scope,
            appScope,
            translator,
            runs,
            replans,
            asked,
            { recordedWhole },
            devicePages,
            { highQuality },
            { rendererOn },
            StandardTestDispatcher(testScheduler),
        )
    }

    private fun chapter(pages: Int, id: Long = 7, unreadable: Int? = null): ReaderChapter =
        ReaderChapter(Chapter.create().copy(id = id, name = "C")).also { chapter ->
            val list = (0 until pages).map { index ->
                val stream = {
                    if (index ==
                        unreadable
                    ) {
                        error("cannot be read")
                    } else {
                        byteArrayOf(index.toByte()).inputStream()
                    }
                }
                ReaderPage(index, stream = stream).apply {
                    this.chapter = chapter
                    status = Page.State.Ready
                }
            }
            chapter.state = ReaderChapter.State.Loaded(list)
            chapter.pageLoader = OwnLoader(image = 0, isLocal = false)
        }

    private suspend fun drawn(translation: MangaReaderPages, chapter: ReaderChapter) =
        chapter.pages!!.map { translation.image(it)?.toList() }

    // A chapter waiting in a paused queue, opened again and again: each reader runs it under the queue's one tap
    @Test
    fun `a queued chapter with nowhere to keep it is paid for once, however often a reader opens it`() = runTest {
        full = true
        val queue = TranslationQueue(
            subjects = emptyList(),
            store = object : TranslationQueueStore {
                override suspend fun load() = emptyList<QueueEntry>()
                override suspend fun save(entries: List<QueueEntry>) = true
            },
            pausedFlag = MutableStateFlow(true),
            runawayFlag = MutableStateFlow(false),
            saveScope = backgroundScope,
            engines = object : EngineSelection {
                override fun selected() = engine
            },
            payees = { chargingPayees },
            isOn = { true },
            settingsVersion = { 0L },
            parallel = { 1 },
            wholeRun = { null },
            taps = storage.taps,
            forgetSpent = storage::forgetSpent,
            startJob = {},
        )
        val tapped = suspend { queue.enqueue(EntryId.Manga(1), listOf(7L to 1L), tap = true, agreed = chargingPayees) }
        val _ = tapped()
        suspend fun opened(): Int {
            val scope = CoroutineScope(coroutineContext + Job())
            val translation = pages(translator(run.copy(payees = chargingPayees)), scope, queue.asked)
            translation.follow(listOf(chapter(pages = 1))) { Manga.create() }
            advanceUntilIdle()
            scope.cancel()
            return readAgain.size
        }

        val paid = List(3) { opened() }
        val _ = tapped()

        (paid to opened()) shouldBe (listOf(1, 1, 1) to 2)
    }

    // Held by the reader, the translated pages of three long strip chapters fill the heap
    @Test
    fun `a translated page is read from its kept file as it is drawn, and says so once it cannot be`() = runTest {
        val scope = CoroutineScope(coroutineContext + Job())
        kept = mapOf(0 to byteArrayOf(5))
        val translation = pages(translator(), scope)
        val chapter = chapter(pages = 1)
        translation.follow(listOf(chapter)) { Manga.create() }
        advanceUntilIdle()

        kept = mapOf(0 to byteArrayOf(6))
        val reread = drawn(translation, chapter)
        keptUnreadable = setOf(0)
        val unreadable = drawn(translation, chapter)

        reread shouldBe listOf(listOf<Byte>(6))
        unreadable shouldBe listOf<List<Byte>?>(null)
        translation.statusOf(7).first() shouldBe TranslationPlanning.FOLDER_UNREADABLE
        scope.cancel()
    }

    // What is drawn after a page's file yields nothing, through the tap its line then offers. The run answers with the
    // very image it did before, so only an entry that says nothing is shown lets the viewer know
    @ParameterizedTest(name = "file {0}, engine charges {1}: {2}")
    @CsvSource(
        "unreadable, false, ENGINE_FAILED",
        "unreadable, true, ENGINE_FAILED",
        "gone, false, NOT_ASKED",
        "gone, true, NOT_ASKED",
    )
    fun `a page whose file yields nothing says so, asks nothing, and is drawn again by a tap`(
        file: String,
        paid: Boolean,
        says: TranslationStatus.Reason,
    ) = runTest {
        val scope = CoroutineScope(coroutineContext + Job())
        val translation = pages(translator(run.copy(payees = chargingPayees.takeIf { paid })), scope)
        val chapter = chapter(pages = 1)
        translation.ask(7)
        translation.follow(listOf(chapter)) { Manga.create() }
        advanceUntilIdle()
        val first = drawn(translation, chapter)
        val arrived = mutableListOf<PageId>()
        scope.launch { translation.arrived.collect { arrived += it } }
        advanceUntilIdle()

        if (file == "gone") written.clear() else keptUnreadable = setOf(0)
        val without = drawn(translation, chapter)
        val status = translation.statusOf(7).first() as TranslationStatus.Original
        val askedBefore = readAgain.size
        advanceUntilIdle()
        val asked = readAgain.size - askedBefore
        keptUnreadable = emptySet()
        arrived.clear()
        translation.ask(7)
        translation.follow(listOf(chapter)) { Manga.create() }
        advanceUntilIdle()

        (first to without) shouldBe (listOf(listOf<Byte>(9, 0)) to listOf<List<Byte>?>(null))
        (status.reason to asked) shouldBe (says to 0)
        (arrived.size to drawn(translation, chapter)) shouldBe (1 to first)
        (translation.statusOf(7).first() is TranslationStatus.Translated) shouldBe true
        scope.cancel()
    }

    // Its run is over though the new page has not replaced it, so no plan counted it kept; its file is still there
    @Test
    fun `a page held before Translate again that cannot be read for a moment says so, and Retry shows it again`() =
        runTest {
            val scope = CoroutineScope(coroutineContext + Job())
            previous = mapOf(0 to byteArrayOf(5))
            val translation = pages(translator(run.copy(payees = chargingPayees)), scope)
            val chapter = chapter(pages = 1)
            translation.follow(listOf(chapter)) { Manga.create() }
            advanceUntilIdle()

            previousUnreadable = true
            val without = drawn(translation, chapter)
            val says = translation.statusOf(7).first()
            previousUnreadable = false
            translation.retry(7)
            translation.follow(listOf(chapter)) { Manga.create() }
            advanceUntilIdle()

            (without to says) shouldBe (listOf<List<Byte>?>(null) to TranslationPlanning.FOLDER_UNREADABLE)
            (drawn(translation, chapter) to readAgain.size) shouldBe (listOf(listOf<Byte>(5)) to 0)
            line(translation) shouldBe "NOT_ASKED"
            scope.cancel()
        }

    // The tap paid for a page that never came, not for the older one shown in its place
    @Test
    fun `a page held before Translate again whose file goes leaves the tap for its new one standing`() = runTest {
        val scope = CoroutineScope(coroutineContext + Job())
        previous = mapOf(0 to byteArrayOf(5))
        failing = ErrorCode.NETWORK_ERROR
        val paid = run.copy(payees = chargingPayees)
        val translator = translator(paid)
        val translation = pages(translator, scope)
        val chapter = chapter(pages = 1)
        translation.ask(7)
        translation.follow(listOf(chapter)) { Manga.create() }
        advanceUntilIdle()
        previous = emptyMap()
        failing = null

        val without = drawn(translation, chapter)
        coEvery { translator.plan(any(), any()) } coAnswers { stamped(paid.copy(engine = "Renamed")) }
        changes.emit(Replan.All)
        advanceUntilIdle()

        without shouldBe listOf<List<Byte>?>(null)
        line(translation) shouldBe "translated"
        scope.cancel()
    }

    // Its old page is decoded again before the chapter is planned anew, which then says what the chapter is
    @Test
    fun `a page that cannot be read between a tap and its plan says nothing of the chapter`() = runTest {
        val scope = CoroutineScope(coroutineContext + Job())
        val translation = pages(translator(run.copy(payees = chargingPayees)), scope)
        val chapter = chapter(pages = 1)
        translation.ask(7)
        translation.follow(listOf(chapter)) { Manga.create() }
        advanceUntilIdle()

        translation.ask(7)
        keptUnreadable = setOf(0)
        val _ = drawn(translation, chapter)
        keptUnreadable = emptySet()
        translation.follow(listOf(chapter)) { Manga.create() }
        advanceUntilIdle()

        line(translation) shouldBe "translated"
        scope.cancel()
    }

    @ParameterizedTest(name = "{0}: Retry reads {1} pages")
    @CsvSource("STORAGE_FAILED, 0, NOT_ASKED", "NETWORK_ERROR, 2, translated")
    fun `Retry on a chapter whose folder could not be read as it was planned is no tap to pay`(
        error: ErrorCode,
        reads: Int,
        says: String,
    ) = runTest {
        val scope = CoroutineScope(coroutineContext + Job())
        val failed = TranslationStatus.Original(TranslationStatus.Reason.ENGINE_FAILED, error)
        val translator = translator(MangaPageTranslator.Plan.Skip(failed))
        val translation = pages(translator, scope)
        val chapter = chapter(pages = 2)
        translation.follow(listOf(chapter)) { Manga.create() }
        advanceUntilIdle()
        val before = translation.statusOf(7).first()

        coEvery { translator.plan(any(), any()) } coAnswers { stamped(run.copy(payees = chargingPayees)) }
        translation.retry(7)
        translation.follow(listOf(chapter)) { Manga.create() }
        advanceUntilIdle()

        before shouldBe failed
        (readAgain.size to line(translation)) shouldBe (reads to says)
        scope.cancel()
    }

    // The tap that paid for the chapter paid for the file now gone; only another tap pays for it again
    @Test
    fun `a chapter whose paid page is gone after Clear is not paid for again as its settings change`() = runTest {
        val scope = CoroutineScope(coroutineContext + Job())
        val paid = run.copy(payees = chargingPayees)
        val translator = translator(paid)
        val translation = pages(translator, scope)
        val chapter = chapter(pages = 1)
        translation.ask(7)
        translation.follow(listOf(chapter)) { Manga.create() }
        advanceUntilIdle()
        written.clear()
        val _ = drawn(translation, chapter)
        val paidFor = readAgain.size

        coEvery { translator.plan(any(), any()) } coAnswers { stamped(paid.copy(engine = "Renamed")) }
        changes.emit(Replan.All)
        advanceUntilIdle()

        (readAgain.size to subjectsMade) shouldBe (paidFor to 2)
        translation.statusOf(7).first() shouldBe TranslationStatus.Original(TranslationStatus.Reason.NOT_ASKED)
        scope.cancel()
    }

    // Every file is deleted, then only some pages are looked at. A page speaks for the tap whose run drew it, so one found
    // gone under a later tap says nothing, and one of a run still out waits for its end, when a free engine reads the
    // chapter again by itself
    @ParameterizedTest(name = "pages {0} found gone {1}, engine charges {2}")
    @CsvSource(
        delimiter = '|',
        textBlock = """
            0           | before the tap    | false | NOT_ASKED   | NOT_ASKED  | 0 | false | 6  | 12
            0           | before the tap    | true  | NOT_ASKED   | NOT_ASKED  | 0 | false | 6  | 12
            0,3         | before the tap    | false | NOT_ASKED   | NOT_ASKED  | 0 | false | 6  | 12
            0,3         | before the tap    | true  | NOT_ASKED   | NOT_ASKED  | 0 | false | 6  | 12
            0,1,2,3,4,5 | before the tap    | false | NOT_ASKED   | NOT_ASKED  | 0 | false | 6  | 12
            0,1,2,3,4,5 | before the tap    | true  | NOT_ASKED   | NOT_ASKED  | 0 | false | 6  | 12
            3           | after the tap     | false | in progress | translated | 0 | true  | 12 | 12
            3           | after the tap     | true  | in progress | translated | 0 | true  | 12 | 12
            0,3         | after the tap     | false | in progress | translated | 1 | true  | 12 | 12
            0,3         | after the tap     | true  | in progress | translated | 1 | true  | 12 | 12
            0,1,2,3,4,5 | after the tap     | false | in progress | translated | 1 | true  | 12 | 12
            0,1,2,3,4,5 | after the tap     | true  | in progress | translated | 1 | true  | 12 | 12
            0           | in its own run    | false | in progress | translated | 0 | true  | 11 | 11
            0           | in its own run    | true  | in progress | NOT_ASKED  | 0 | false | 6  | 11
            0,3         | in its own run    | false | in progress | translated | 0 | true  | 11 | 11
            0,3         | in its own run    | true  | in progress | NOT_ASKED  | 0 | false | 6  | 11
            0,1,2,3,4,5 | in its own run    | false | in progress | translated | 0 | true  | 11 | 11
            0,1,2,3,4,5 | in its own run    | true  | in progress | NOT_ASKED  | 0 | false | 6  | 11
            0           | after a later run | false | NOT_ASKED   | NOT_ASKED  | 0 | false | 12 | 18
            0           | after a later run | true  | NOT_ASKED   | NOT_ASKED  | 0 | false | 12 | 18
            0,3         | after a later run | false | NOT_ASKED   | NOT_ASKED  | 0 | false | 12 | 18
            0,3         | after a later run | true  | NOT_ASKED   | NOT_ASKED  | 0 | false | 12 | 18
            0,1,2,3,4,5 | after a later run | false | NOT_ASKED   | NOT_ASKED  | 0 | false | 12 | 18
            0,1,2,3,4,5 | after a later run | true  | NOT_ASKED   | NOT_ASKED  | 0 | false | 12 | 18""",
    )
    fun `pages found gone speak only for the tap that drew them, and one more tap finishes the chapter`(
        looked: String,
        moment: String,
        paid: Boolean,
        lineAtOnce: String,
        lineSettled: String,
        lookedAtDrawn: Int,
        wholeSettled: Boolean,
        sentSettled: Int,
        sentAfterATap: Int,
    ) = runTest {
        val scope = CoroutineScope(coroutineContext + Job())
        val translation = pages(translator(run.copy(payees = chargingPayees.takeIf { paid })), scope)
        val chapter = chapter(pages = 6)
        val tap = {
            translation.ask(7)
            translation.follow(listOf(chapter)) { Manga.create() }
            advanceUntilIdle()
        }
        val whole = List(6) { listOf<Byte>(9, it.toByte()) }
        val held = CompletableDeferred<Unit>()
        if (moment == "in its own run") {
            reads = held
            readsHeldFrom = 5
        }
        tap()
        if (moment == "after a later run") {
            written.clear()
            tap()
        }
        written.clear()
        if (moment == "after the tap") {
            reads = held
            readsHeldFrom = 1
            tap()
        }

        val drawnAtOnce = looked.split(",").mapNotNull { translation.image(chapter.pages!![it.toInt()]) }.size
        val atOnce = line(translation)
        held.complete(Unit)
        advanceUntilIdle()
        val settled = line(translation)
        val sent = readAgain.size
        val drawnWhole = drawn(translation, chapter) == whole
        tap()

        (atOnce to settled) shouldBe (lineAtOnce to lineSettled)
        (drawnAtOnce to drawnWhole) shouldBe (lookedAtDrawn to wholeSettled)
        (sent to readAgain.size) shouldBe (sentSettled to sentAfterATap)
        (drawn(translation, chapter) to line(translation)) shouldBe (whole to "translated")
        scope.cancel()
    }

    // The chapter's line: its reason, or its run's count while one is out
    private suspend fun line(translation: MangaReaderPages) =
        when (val status = translation.statusOf(7).first()) {
            is TranslationStatus.Original -> status.reason.name
            else -> if (translation.progress(7).first() != null) "in progress" else "translated"
        }

    // A new page replaces the old one's file before it is shown, so the old one, decoded between the two, has no file
    @ParameterizedTest(name = "the old page is {0}")
    @ValueSource(strings = ["an earlier tap's", "held before Translate again"])
    fun `an old page decoded as its run writes the new one leaves that run going`(old: String) = runTest {
        val scope = CoroutineScope(coroutineContext + Job())
        val translator = translator(run.copy(payees = chargingPayees))
        val translation = pages(translator, scope)
        val chapter = chapter(pages = 3)
        val tap = {
            translation.ask(7)
            translation.follow(listOf(chapter)) { Manga.create() }
            advanceUntilIdle()
        }
        if (old == "an earlier tap's") tap() else previous = mapOf(0 to byteArrayOf(5))
        written.clear()
        readAgain.clear()
        val between = mutableListOf<ByteArray?>()
        betweenWriteAndShow = { index ->
            val kept = written.remove(index)!!
            previous = emptyMap()
            between += translation.image(chapter.pages!![index])
            written[index] = kept
        }

        tap()

        between shouldBe listOf(null, null, null)
        (readAgain.size to line(translation)) shouldBe (3 to "translated")
        drawn(translation, chapter) shouldBe List(3) { listOf<Byte>(9, it.toByte()) }
        scope.cancel()
    }

    // The tap that paid for the page is spent though its run was still out as the page was found gone
    @ParameterizedTest(name = "{0}")
    @ValueSource(
        strings = ["its settings change", "the reader leaves it and returns", "its series is switched off and on"],
    )
    fun `a paid page gone while its run is out is not paid for again as`(then: String) = runTest {
        val scope = CoroutineScope(coroutineContext + Job())
        val paid = run.copy(payees = chargingPayees)
        val translator = translator(paid)
        val translation = pages(translator, scope)
        val chapter = chapter(pages = 2)
        reads = CompletableDeferred()
        readsHeldFrom = 1
        translation.ask(7)
        translation.follow(listOf(chapter)) { Manga.create() }
        advanceUntilIdle()
        written.clear()
        val _ = translation.image(chapter.pages!![0])

        when (then) {
            "its settings change" -> {
                coEvery { translator.plan(any(), any()) } coAnswers { stamped(paid.copy(engine = "Renamed")) }
                changes.emit(Replan.All)
            }
            "the reader leaves it and returns" -> translation.follow(emptyList()) { Manga.create() }
            else -> translation.reset()
        }
        translation.follow(listOf(chapter)) { Manga.create() }
        reads!!.complete(Unit)
        advanceUntilIdle()

        readAgain.count { it == listOf<Byte>(0) } shouldBe 1
        line(translation) shouldBe "NOT_ASKED"
        scope.cancel()
    }

    // Nobody looks at a page after the delete, so only the delete itself can end the tap that paid for it. Translate
    // again deletes nothing, but the chapter it finds whole ended its tap as it became so
    @ParameterizedTest(name = "{0}, tapped {1}, then {2}")
    @MethodSource("deletedThen")
    fun `a paid chapter is paid for again after its translation is deleted only by a tap made since`(
        ended: String,
        tapped: String,
        then: String,
        sent: IntRange,
        mostPerPage: Int,
        line: String,
    ) = runTest {
        val scope = CoroutineScope(coroutineContext + Job())
        val paid = run.copy(payees = chargingPayees)
        val translator = translator(paid)
        val translation = pages(translator, scope)
        val chapter = chapter(pages = 6)
        val follow = {
            translation.follow(listOf(chapter)) { Manga.create() }
            advanceUntilIdle()
        }
        val tap = {
            translation.ask(7)
            follow()
        }
        val held = CompletableDeferred<Unit>()
        if (tapped.startsWith("during")) {
            reads = held
            readsHeldFrom = 3
        }
        tap()

        when (ended) {
            "Clear" -> storage.clear()
            "Delete" -> storage.forget(listOf(chapterKey)) {}
            else -> storage.renew(listOf(chapterKey), "en") {}
        }
        written.clear()
        if (ended != "Clear") changes.emit(Replan.Ended(setOf(ChapterKey(StoredType.MANGA, 7))))
        advanceUntilIdle()
        if (tapped == "during, its run over first") {
            held.complete(Unit)
            advanceUntilIdle()
        }
        if (tapped == "after") tap()
        when (then) {
            "a setting changes" -> {
                coEvery { translator.plan(any(), any()) } coAnswers { stamped(paid.copy(engine = "Renamed")) }
                changes.emit(Replan.All)
            }
            "a draw setting changes" -> {
                coEvery { translator.plan(any(), any()) } coAnswers { stamped(paid.copy(decision = "serif")) }
                changes.emit(Replan.All)
            }
            "the reader leaves it and returns" -> translation.follow(emptyList()) { Manga.create() }
            else -> translation.reset()
        }
        follow()
        held.complete(Unit)
        advanceUntilIdle()

        (readAgain.size in sent) shouldBe true
        readAgain.groupingBy { it }.eachCount().values.max() shouldBe mostPerPage
        line(translation) shouldBe line
        scope.cancel()
    }

    // Four pages, one of them out as the translation is deleted: being read, or read and being drawn. A page read since
    // Clear is kept, since only a page being drawn then was the old generation's; a free engine goes on
    @ParameterizedTest(name = "{0}, charges {1}, page {3} being {2}, tapped again {4}: sent {5}, dropped {6}, {7}")
    @CsvSource(
        "Clear, true, read, 1, false, 2, 0, NOT_ASKED",
        "Clear, true, read, 1, true, 6, 0, translated",
        "Clear, true, drawn, 1, false, 2, 1, NOT_ASKED",
        "Clear, true, drawn, 1, true, 6, 1, translated",
        "Clear, true, drawn, 3, false, 4, 1, NOT_ASKED",
        "Delete, true, read, 1, false, 2, 1, NOT_ASKED",
        "Delete, true, read, 1, true, 6, 1, translated",
        "Clear, false, read, 1, false, 4, 0, translated",
        "Clear, false, drawn, 3, false, 4, 1, NOT_ASKED",
    )
    fun `a run whose translation is deleted sends nothing more, and a tap made since pays for its own run alone`(
        ended: String,
        charges: Boolean,
        stage: String,
        page: Int,
        again: Boolean,
        sent: Int,
        dropped: Int,
        line: String,
    ) = runTest {
        val scope = CoroutineScope(coroutineContext + Job())
        val translation = pages(translator(run.copy(payees = chargingPayees.takeIf { charges })), scope)
        val chapter = chapter(pages = 4)
        val tap = {
            translation.ask(7)
            translation.follow(listOf(chapter)) { Manga.create() }
            advanceUntilIdle()
        }
        val held = CompletableDeferred<Unit>()
        if (stage == "read") {
            reads = held
            readsHeldFrom = page
        } else {
            draws = page to held
        }
        tap()

        if (ended == "Clear") storage.clear() else storage.forget(listOf(chapterKey)) { runs.stop { true } }
        written.clear()
        if (ended == "Delete") changes.emit(Replan.Ended(setOf(chapterKey.key)))
        advanceUntilIdle()
        if (again) tap()
        held.complete(Unit)
        advanceUntilIdle()

        Triple(readAgain.size, readAgain.size - folder.pagesKept, line(translation)) shouldBe
            Triple(sent, dropped, line)
        scope.cancel()
    }

    // The tap lands in the queue once the translation is deleted, before the chapter's pages are there
    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = ["Clear", "Delete"])
    fun `a run planned before its translation was deleted sends nothing under a tap made since`(ended: String) =
        runTest {
            val scope = CoroutineScope(coroutineContext + Job())
            val translation = pages(translator(run.copy(payees = chargingPayees)), scope)
            val chapter = chapter(pages = 4)
            val loaded = chapter.state
            chapter.state = ReaderChapter.State.Loading
            translation.follow(listOf(chapter)) { Manga.create() }
            advanceUntilIdle()

            if (ended == "Clear") storage.clear() else storage.forget(listOf(chapterKey)) { runs.stop { true } }
            queuedAsks.value = mapOf(chapterKey.key to TapAsk(chargingPayees))
            advanceUntilIdle()
            chapter.state = loaded
            advanceUntilIdle()

            Triple(readAgain.size, readAgain.size - folder.pagesKept, line(translation)) shouldBe
                Triple(0, 0, "NOT_ASKED")
            scope.cancel()
        }

    // The tap stands, so the pages are asked for once the chapter is planned anew, each paid page kept
    @Test
    fun `a run planned before Translate again sends nothing until the chapter is planned anew`() = runTest {
        val scope = CoroutineScope(coroutineContext + Job())
        val translation = pages(translator(run.copy(payees = chargingPayees)), scope)
        val chapter = chapter(pages = 4)
        val loaded = chapter.state
        chapter.state = ReaderChapter.State.Loading
        translation.ask(7)
        translation.follow(listOf(chapter)) { Manga.create() }
        advanceUntilIdle()

        storage.renew(listOf(chapterKey), "en") { runs.stop { true } }
        chapter.state = loaded
        advanceUntilIdle()
        val late = readAgain.size
        changes.emit(Replan.Ended(setOf(chapterKey.key)))
        advanceUntilIdle()

        Triple(late, readAgain.size, folder.pagesKept) shouldBe Triple(0, 4, 4)
        scope.cancel()
    }

    // The later tap's pages wait for the models, not kept yet, as the run of the tap before it ends
    @Test
    fun `a run ending after another tap leaves that tap to translate the chapter once the models land`() = runTest {
        val scope = CoroutineScope(coroutineContext + Job())
        val translation = pages(translator(run.copy(payees = chargingPayees)), scope)
        val chapter = chapter(pages = 2)
        val tap = {
            translation.ask(7)
            translation.follow(listOf(chapter)) { Manga.create() }
            advanceUntilIdle()
        }
        reads = CompletableDeferred()
        tap()
        models.value = ModelsState.MISSING
        tap()

        reads!!.complete(Unit)
        advanceUntilIdle()
        models.value = ModelsState.READY
        changes.emit(Replan.Type(StoredType.MANGA))
        advanceUntilIdle()

        (readAgain.size to line(translation)) shouldBe (2 to "translated")
        scope.cancel()
    }

    // The run counted the page as kept before its file went, so it still ends whole
    @Test
    fun `a page gone while the rest translate leaves the chapter untranslated once they are done`() = runTest {
        val scope = CoroutineScope(coroutineContext + Job())
        kept = mapOf(0 to byteArrayOf(5))
        reads = CompletableDeferred()
        val translation = pages(translator(run.copy(payees = chargingPayees)), scope)
        val chapter = chapter(pages = 2)
        translation.ask(7)
        translation.follow(listOf(chapter)) { Manga.create() }
        advanceUntilIdle()
        kept = emptyMap()
        val _ = translation.image(chapter.pages!![0])

        reads!!.complete(Unit)
        advanceUntilIdle()

        readAgain.size shouldBe 1
        drawn(translation, chapter) shouldBe listOf(null, listOf<Byte>(9, 1))
        translation.statusOf(7).first() shouldBe
            TranslationStatus.Original(TranslationStatus.Reason.NOT_ASKED, partly = true)
        scope.cancel()
    }

    // With the models away its kept pages alone are served, so a gone page gives that reason until they land, and the
    // tap that paid for it does not pay again then
    @Test
    fun `a page gone from a chapter served its kept pages says why no more is read, then waits for a tap`() = runTest {
        val scope = CoroutineScope(coroutineContext + Job())
        models.value = ModelsState.MISSING
        kept = mapOf(0 to byteArrayOf(5))
        val translation = pages(translator(run.copy(payees = chargingPayees)), scope)
        val chapter = chapter(pages = 1)
        translation.ask(7)
        translation.follow(listOf(chapter)) { Manga.create() }
        advanceUntilIdle()

        kept = emptyMap()
        val without = drawn(translation, chapter)
        val away = translation.statusOf(7).first()
        models.value = ModelsState.READY
        changes.emit(Replan.Type(StoredType.MANGA))
        advanceUntilIdle()

        without shouldBe listOf<List<Byte>?>(null)
        away shouldBe TranslationStatus.Original(TranslationStatus.Reason.MODELS_MISSING)
        translation.statusOf(7).first() shouldBe TranslationStatus.Original(TranslationStatus.Reason.NOT_ASKED)
        readAgain.size shouldBe 0
        scope.cancel()
    }

    // The old page's read, out while Translate again replaced it, finds its file gone; what replaced it stays
    @ParameterizedTest(name = "the new page is the same image: {0}")
    @ValueSource(booleans = [true, false])
    fun `a page read while its replacement arrived draws the replacement`(same: Boolean) = runTest {
        val scope = CoroutineScope(coroutineContext + Job())
        previous = mapOf(0 to if (same) byteArrayOf(9, 0) else byteArrayOf(5))
        reads = CompletableDeferred()
        val translation = pages(translator(), scope)
        val chapter = chapter(pages = 1)
        translation.follow(listOf(chapter)) { Manga.create() }
        advanceUntilIdle()
        val reading = CompletableDeferred<Unit>().also { keptReads = it }
        val drawn = async { drawn(translation, chapter) }
        runCurrent()

        reads!!.complete(Unit)
        runCurrent()
        previous = emptyMap()
        reading.complete(Unit)
        advanceUntilIdle()

        drawn.await() shouldBe listOf(listOf<Byte>(9, 0))
        (translation.statusOf(7).first() is TranslationStatus.Translated) shouldBe true
        scope.cancel()
    }

    // A page of a first reading alone may be in no file, its write having failed, or its file may hold an older page
    @ParameterizedTest(name = "file holds {0}: drawn as {1}")
    @CsvSource("nothing, 7", "an older page, 7", "this page and then a newer one, 8")
    fun `a page shown without being kept is drawn from its own bytes until a file holds it`(
        file: String,
        shows: Byte,
    ) = runTest {
        val scope = CoroutineScope(coroutineContext + Job())
        unfinished = mapOf(0 to byteArrayOf(7))
        val translation = pages(translator(), scope)
        val chapter = chapter(pages = 1)
        if (file == "an older page") previous = mapOf(0 to byteArrayOf(5))
        if (file.startsWith("this page")) previous = mapOf(0 to byteArrayOf(7))
        translation.follow(listOf(chapter)) { Manga.create() }
        advanceUntilIdle()
        if (file.startsWith("this page")) previous = mapOf(0 to byteArrayOf(8))

        drawn(translation, chapter) shouldBe listOf(listOf(shows))
        scope.cancel()
    }

    // Each read of a page in an archive walks it from its start
    @Test
    fun `a downloaded strip's pages are each read once, though each is fed with the two beside it`() = runTest {
        val scope = CoroutineScope(coroutineContext + Job())
        val loader = OwnLoader(image = 3, count = 12)
        onDevice = loader
        val translator = translator()
        coEvery { translator.part(any(), any(), any(), any(), any()) } coAnswers {
            val beside = arg<suspend (Boolean) -> Neighbour?>(4)
            val _ = beside(false)
            val _ = beside(true)
            MangaPart(secondArg(), "page", "k", "r", 100, 1400, read = { byteArrayOf(0) })
        }
        val translation = pages(translator, scope)
        val chapter = chapter(pages = 12).apply { pageLoader = OwnLoader(image = 0) }

        translation.follow(listOf(chapter)) { Manga.create() }
        advanceUntilIdle()

        loader.taken.sorted() shouldBe (0 until 12).toList()
        scope.cancel()
    }

    // Drawn again from its record for free, asking no engine: a failure there is none of an engine's
    @ParameterizedTest(name = "engine charges {0}, the redraw fails with {1}: {2}")
    @CsvSource(
        "true, UNKNOWN, NOT_ASKED",
        "true, STORAGE_FAILED, ENGINE_FAILED",
        "false, UNKNOWN, ENGINE_FAILED",
    )
    fun `a free redraw that fails in a chapter nobody agreed to pay for leaves it waiting for Translate`(
        paid: Boolean,
        code: ErrorCode,
        shows: TranslationStatus.Reason,
    ) = runTest {
        val scope = CoroutineScope(coroutineContext + Job())
        redrawFails = code
        val translation = pages(translator(run.copy(payees = chargingPayees.takeIf { paid })), scope)

        translation.follow(listOf(chapter(pages = 2))) { Manga.create() }
        advanceUntilIdle()

        (translation.statusOf(7).first() as TranslationStatus.Original).reason shouldBe shows
        scope.cancel()
    }

    @Test
    fun `a page already kept is drawn translated at once, and its original again after a reset`() = runTest {
        val scope = CoroutineScope(coroutineContext + Job())
        kept = mapOf(0 to byteArrayOf(5))
        val translation = pages(translator(), scope)
        val chapter = chapter(pages = 1)
        val arrived = mutableListOf<PageId>()
        scope.launch { translation.arrived.collect { arrived += it } }

        translation.follow(listOf(chapter)) { Manga.create() }
        advanceUntilIdle()
        val shown = drawn(translation, chapter)
        translation.reset()
        advanceUntilIdle()

        (shown to drawn(translation, chapter)) shouldBe (listOf(listOf<Byte>(5)) to listOf<List<Byte>?>(null))
        arrived shouldBe listOf(PageId(7, 0), PageId(7, 0))
        scope.cancel()
    }

    // Summed over the pages shown, none for a page kept before the count was, nor once the original is shown
    @Test
    fun `a chapter says how many spots its shown pages leave as drawn`() = runTest {
        val scope = CoroutineScope(coroutineContext + Job())
        fun page(spots: Int) = byteArrayOf(5) + "reikai.spots:".toByteArray() + spots.toByte()
        kept = mapOf(0 to page(1), 1 to byteArrayOf(5), 2 to page(2))
        val translation = pages(translator(), scope)

        translation.follow(listOf(chapter(pages = 3))) { Manga.create() }
        advanceUntilIdle()
        translation.statusOf(7).first() shouldBe TranslationStatus.Translated("Engine", "ja", "en", spots = 3)

        translation.reset()
        advanceUntilIdle()
        (translation.statusOf(7).first() is TranslationStatus.Translated) shouldBe false
        scope.cancel()
    }

    @Test
    fun `a page of nothing but spots shows its original and is counted, until its chapter is let go`() = runTest {
        val scope = CoroutineScope(coroutineContext + Job())
        kept = mapOf(0 to "reikai.spots:".toByteArray() + 2, 1 to byteArrayOf(5))
        val translation = pages(translator(), scope)
        val chapter = chapter(pages = 2)
        val arrived = mutableListOf<PageId>()
        scope.launch { translation.arrived.collect { arrived += it } }

        translation.follow(listOf(chapter)) { Manga.create() }
        advanceUntilIdle()
        drawn(translation, chapter) shouldBe listOf(null, listOf<Byte>(5))
        arrived shouldBe listOf(PageId(7, 1))
        translation.statusOf(7).first() shouldBe TranslationStatus.Translated("Engine", "ja", "en", spots = 2)

        // Its page not there yet, each time the chapter comes back
        val pages = kept
        reads = CompletableDeferred()
        for (letGo in listOf({ translation.reset() }, { translation.follow(emptyList()) { Manga.create() } })) {
            kept = pages
            translation.follow(listOf(chapter)) { Manga.create() }
            advanceUntilIdle()
            translation.statusOf(7).first() shouldBe TranslationStatus.Translated("Engine", "ja", "en", spots = 2)
            letGo()
            kept = pages - 0
            translation.follow(listOf(chapter)) { Manga.create() }
            advanceUntilIdle()
            translation.statusOf(7).first() shouldBe TranslationStatus.Translated("Engine", "ja", "en")
            translation.reset()
        }
        reads!!.complete(Unit)
        advanceUntilIdle()
        scope.cancel()
    }

    // A burst larger than any fixed buffer, the viewer's collector unable to run until the burst is over
    @Test
    fun `a long chapter replanned to its originals draws every translated page again`() = runTest {
        val scope = CoroutineScope(coroutineContext + Job())
        val translator = translator()
        val translation = pages(translator, scope)
        val chapter = chapter(pages = 90)
        translation.follow(listOf(chapter)) { Manga.create() }
        advanceUntilIdle()
        val arrived = mutableSetOf<PageId>()
        scope.launch { translation.arrived.collect { arrived += it } }
        advanceUntilIdle()
        coEvery { translator.plan(any(), any()) } returns MangaPageTranslator.Plan.Skip(TranslationStatus.Off)

        changes.emit(Replan.All)
        advanceUntilIdle()

        arrived shouldBe chapter.pages!!.map(translation::idOf).toSet()
        scope.cancel()
    }

    // The viewer's collector held on an earlier page while a page is shown and its chapter run again, so the page is
    // added and taken back between two maps it reads: drawn again all the same, as a decode may hold its translation
    @Test
    fun `a page shown and run again while the viewer is busy is drawn again`() = runTest {
        val scope = CoroutineScope(coroutineContext + Job())
        kept = mapOf(0 to byteArrayOf(5))
        val translator = translator()
        val translation = pages(translator, scope)
        val first = chapter(pages = 1, id = 7)
        val second = chapter(pages = 1, id = 8)
        val busy = CompletableDeferred<Unit>()
        val arrived = mutableListOf<PageId>()
        scope.launch {
            translation.arrived.collect {
                arrived += it
                busy.await()
            }
        }
        advanceUntilIdle()
        translation.follow(listOf(first)) { Manga.create() }
        advanceUntilIdle()
        translation.follow(listOf(first, second)) { Manga.create() }
        advanceUntilIdle()
        coEvery { translator.plan(any(), any()) } returns MangaPageTranslator.Plan.Skip(TranslationStatus.Off)

        changes.emit(Replan.All)
        advanceUntilIdle()
        busy.complete(Unit)
        advanceUntilIdle()

        arrived.toSet() shouldBe setOf(PageId(7, 0), PageId(8, 0))
        scope.cancel()
    }

    // As before the reader's pages were state: a page of a chapter out of reach is drawn again only when decoded again
    @Test
    fun `a chapter the reader moved away from asks no page of its to be drawn again`() = runTest {
        val scope = CoroutineScope(coroutineContext + Job())
        kept = mapOf(0 to byteArrayOf(5))
        val translation = pages(translator(), scope)
        val left = chapter(pages = 1, id = 7)
        translation.follow(listOf(left)) { Manga.create() }
        advanceUntilIdle()
        val arrived = mutableListOf<PageId>()
        scope.launch { translation.arrived.collect { arrived += it } }
        advanceUntilIdle()

        translation.follow(listOf(chapter(pages = 1, id = 8))) { Manga.create() }
        advanceUntilIdle()

        (PageId(7, 0) in arrived) shouldBe false
        scope.cancel()
    }

    @Test
    fun `a chapter the reader moved away from is let go, its pages drawn as their originals again`() = runTest {
        val scope = CoroutineScope(coroutineContext + Job())
        kept = mapOf(0 to byteArrayOf(5))
        val translation = pages(translator(), scope)
        val left = chapter(pages = 1, id = 7)
        translation.follow(listOf(left)) { Manga.create() }
        advanceUntilIdle()
        val shown = drawn(translation, left)

        translation.follow(listOf(chapter(pages = 1, id = 8))) { Manga.create() }
        advanceUntilIdle()

        shown shouldBe listOf(listOf<Byte>(5))
        drawn(translation, left) shouldBe listOf<List<Byte>?>(null)
        translation.statusOf(7).first() shouldBe TranslationStatus.Off
        scope.cancel()
    }

    @Test
    fun `pages not kept yet are translated in the background, each drawn as it lands`() = runTest {
        val scope = CoroutineScope(coroutineContext + Job())
        val translation = pages(translator(), scope)
        val chapter = chapter(pages = 3)

        translation.follow(listOf(chapter)) { Manga.create() }
        advanceUntilIdle()

        drawn(translation, chapter) shouldBe (0 until 3).map { listOf<Byte>(9, it.toByte()) }
        scope.cancel()
    }

    @Test
    fun `switching to classic cancels pending translation and replans the open chapter`() = runTest {
        val scope = CoroutineScope(coroutineContext + Job())
        val translator = translator()
        val gate = CompletableDeferred<Unit>()
        var waiting = false
        var delivered = false
        coEvery { translator.part(any(), any(), any(), any(), any()) } coAnswers {
            waiting = true
            gate.await()
            delivered = true
            MangaPart(secondArg(), "page", "k", "r", 1000, 1400, read = arg(3))
        }
        val translation = pages(translator, scope)
        val open = listOf(chapter(pages = 2))
        translation.follow(open) { Manga.create() }
        advanceUntilIdle()
        waiting shouldBe true
        highQuality = false
        translation.reset()
        translation.follow(open) { Manga.create() }
        gate.complete(Unit)
        advanceUntilIdle()
        delivered shouldBe false
        translation.statusOf(7).first() shouldBe TranslationStatus.Original(TranslationStatus.Reason.CLASSIC_RENDERER)
        scope.cancel()
    }

    @Test
    fun `on the classic renderer a chapter reads no page and says the high quality renderer shows them`() = runTest {
        val scope = CoroutineScope(coroutineContext + Job())
        highQuality = false
        val translation = pages(translator(), scope)

        translation.follow(listOf(chapter(pages = 2))) { Manga.create() }
        advanceUntilIdle()

        (translation.statusOf(7).first() to partsMade) shouldBe
            (TranslationStatus.Original(TranslationStatus.Reason.CLASSIC_RENDERER) to emptyList<Int>())
        scope.cancel()
    }

    @Test
    fun `a high quality renderer that is on but not working is not named as one to turn on`() = runTest {
        val scope = CoroutineScope(coroutineContext + Job())
        highQuality = false
        rendererOn = true
        val translation = pages(translator(), scope)

        translation.follow(listOf(chapter(pages = 2))) { Manga.create() }
        advanceUntilIdle()

        translation.statusOf(7).first() shouldBe TranslationStatus.Original(TranslationStatus.Reason.RENDERER_FAILED)
        scope.cancel()
    }

    @Test
    fun `a long chapter's pages are read for translation a few at a time, not all at once`() = runTest {
        val scope = CoroutineScope(coroutineContext + Job())
        val translator = translator()
        val gate = CompletableDeferred<Unit>()
        var reading = 0
        var mostAtOnce = 0
        coEvery { translator.part(any(), any(), any(), any(), any()) } coAnswers {
            reading++
            mostAtOnce = maxOf(mostAtOnce, reading)
            gate.await()
            reading--
            MangaPart(secondArg(), "page", "k", "r", 1000, 1400, read = arg(3))
        }
        val translation = pages(translator, scope)

        translation.follow(listOf(chapter(pages = 8))) { Manga.create() }
        advanceUntilIdle()

        mostAtOnce shouldBe 3
        gate.complete(Unit)
        scope.cancel()
    }

    @ParameterizedTest(name = "engine charges {0}, {1} of 2 pages drawn: recorded {2}")
    @CsvSource("false, 2, EN C", "false, 1, ", "true, 2, null", "true, 1, ")
    fun `a chapter drawn whole is recorded once, its name read only as far as it was asked`(
        paid: Boolean,
        drawn: Int,
        recordedAs: String?,
    ) = runTest {
        val scope = CoroutineScope(coroutineContext + Job())
        // Unasked under a charging engine only the kept pages are drawn, else the run draws the rest; a page the
        // run cannot read is never drawn
        kept = if (paid) (0 until drawn).associateWith { byteArrayOf(5) } else emptyMap()
        val translation = pages(translator(run.copy(payees = chargingPayees.takeIf { paid })), scope)
        val chapter = chapter(pages = 2).apply { if (drawn < 2) pages!!.last().stream = null }

        translation.follow(listOf(chapter)) { Manga.create() }
        advanceUntilIdle()

        folder.finished shouldBe listOfNotNull(recordedAs).map { it.takeUnless { name -> name == "null" } }
        scope.cancel()
    }

    @ParameterizedTest(name = "models {0}: {1}")
    @CsvSource("DOWNLOADING, DOWNLOADING", "MISSING, MODELS_MISSING", "FAILED, MODELS_FAILED")
    fun `with the page models missing a page not kept says where their download stands and none is read`(
        state: ModelsState,
        reason: TranslationStatus.Reason,
    ) = runTest {
        val scope = CoroutineScope(coroutineContext + Job())
        models.value = state
        val translation = pages(translator(), scope)
        val chapter = chapter(pages = 1)

        translation.follow(listOf(chapter)) { Manga.create() }
        advanceUntilIdle()

        translation.statusOf(7).first() shouldBe TranslationStatus.Original(reason)
        (drawn(translation, chapter) to readAgain) shouldBe (listOf<List<Byte>?>(null) to emptyList<List<Byte>>())
        scope.cancel()
    }

    // Drawing a finished page needs no model nor engine: a clean install whose folder holds a translated chapter shows
    // it at once, asking and paying nothing, and says why only where a page is not kept
    @ParameterizedTest(name = "{0}, every page kept {1}")
    @CsvSource(
        "page models missing, true,",
        "page models missing, false,",
        "engine not ready, true, DOWNLOADING",
        "engine not ready, false, DOWNLOADING",
        "language it cannot translate, true, UNSUPPORTED_LANGUAGE",
        "no engine set up, true, NO_ENGINE",
        "no engine set up, false, NO_ENGINE",
        "language its page reader cannot read, true, UNREADABLE_LANGUAGE",
    )
    fun `with no model or engine ready the pages kept whole are drawn and nothing is read`(
        why: String,
        allKept: Boolean,
        reason: TranslationStatus.Reason?,
    ) = runTest {
        val scope = CoroutineScope(coroutineContext + Job())
        kept = if (allKept) mapOf(0 to byteArrayOf(5), 1 to byteArrayOf(6)) else mapOf(0 to byteArrayOf(5))
        val translator = if (reason != null) {
            translator(MangaPageTranslator.Plan.Skip(TranslationStatus.Original(reason))).also {
                coEvery { it.plan(any(), any(), true) } returns run
            }
        } else {
            models.value = ModelsState.MISSING
            translator()
        }
        val translation = pages(translator, scope)
        val chapter = chapter(pages = 2)

        translation.follow(listOf(chapter)) { Manga.create() }
        advanceUntilIdle()

        drawn(translation, chapter) shouldBe listOf(listOf<Byte>(5), listOf<Byte>(6).takeIf { allKept })
        (translation.statusOf(7).first() is TranslationStatus.Original) shouldBe !allKept
        readAgain shouldBe emptyList<List<Byte>>()
        scope.cancel()
    }

    // It may hold pages an engine since changed drew, which would be paid for again
    @Test
    fun `a chapter whose storage folder cannot be read says so and reads no page`() = runTest {
        val scope = CoroutineScope(coroutineContext + Job())
        folder.unreadable = true
        val translation = pages(translator(), scope)
        val chapter = chapter(pages = 2)

        translation.follow(listOf(chapter)) { Manga.create() }
        advanceUntilIdle()

        translation.statusOf(7).first() shouldBe TranslationPlanning.FOLDER_UNREADABLE
        (subjectsMade to readAgain) shouldBe (0 to emptyList<List<Byte>>())
        scope.cancel()
    }

    // Two plans of one chapter differ only in their stamp: a change that decides no page leaves its pages drawn and its
    // run alone
    @Test
    fun `a change that decides no page leaves a chapter's pages drawn and its run alone`() = runTest {
        val scope = CoroutineScope(coroutineContext + Job())
        kept = mapOf(0 to byteArrayOf(5))
        val translation = pages(translator(), scope)
        val arrived = mutableListOf<PageId>()
        scope.launch { translation.arrived.collect { arrived += it } }
        translation.follow(listOf(chapter(pages = 1))) { Manga.create() }
        advanceUntilIdle()

        changes.emit(Replan.All)
        advanceUntilIdle()

        (arrived to subjectsMade) shouldBe (listOf(PageId(7, 0)) to 1)
        scope.cancel()
    }

    // Its picture is on the phone already, so it needs neither the models nor the engine, but is still short of done
    @Test
    fun `with the page models away an unfinished page is shown, nothing is read and the reason stays`() = runTest {
        val scope = CoroutineScope(coroutineContext + Job())
        models.value = ModelsState.MISSING
        previous = mapOf(0 to byteArrayOf(5))
        val translation = pages(translator(), scope)
        val chapter = chapter(pages = 1)

        translation.follow(listOf(chapter)) { Manga.create() }
        advanceUntilIdle()

        drawn(translation, chapter) shouldBe listOf(listOf<Byte>(5))
        translation.statusOf(7).first() shouldBe
            TranslationStatus.Original(TranslationStatus.Reason.MODELS_MISSING, partly = true)
        (readAgain to subjectsMade) shouldBe (emptyList<List<Byte>>() to 0)
        scope.cancel()
    }

    // The models moving on only changes why a page is not kept: the reason moves in place, the kept page stays drawn
    @Test
    fun `a chapter served its kept pages takes the models' new state in place, its pages left drawn`() = runTest {
        val scope = CoroutineScope(coroutineContext + Job())
        models.value = ModelsState.MISSING
        kept = mapOf(0 to byteArrayOf(5))
        val translation = pages(translator(), scope)
        val arrived = mutableListOf<PageId>()
        scope.launch { translation.arrived.collect { arrived += it } }
        translation.follow(listOf(chapter(pages = 2))) { Manga.create() }
        advanceUntilIdle()

        models.value = ModelsState.DOWNLOADING
        changes.emit(Replan.Type(StoredType.MANGA))
        advanceUntilIdle()

        translation.statusOf(7).first() shouldBe
            TranslationStatus.Original(TranslationStatus.Reason.DOWNLOADING, partly = true)
        arrived shouldBe listOf(PageId(7, 0))
        scope.cancel()
    }

    // A page that cannot be read is no page kept, so the chapter says why rather than translated over an original
    @Test
    fun `a chapter served its kept pages with a page that cannot be read says why`() = runTest {
        val scope = CoroutineScope(coroutineContext + Job())
        models.value = ModelsState.MISSING
        kept = mapOf(0 to byteArrayOf(5))
        val translation = pages(translator(), scope)

        translation.follow(listOf(chapter(pages = 2, unreadable = 1))) { Manga.create() }
        advanceUntilIdle()

        translation.statusOf(7).first() shouldBe
            TranslationStatus.Original(TranslationStatus.Reason.MODELS_MISSING, partly = true)
        scope.cancel()
    }

    // Translate again and Delete translation move no stamp or epoch any more, so they reach an open reader by name
    @Test
    fun `a chapter translated again in an open reader draws its originals and runs again`() = runTest {
        val scope = CoroutineScope(coroutineContext + Job())
        kept = mapOf(0 to byteArrayOf(5))
        val translation = pages(translator(), scope)
        val arrived = mutableListOf<PageId>()
        scope.launch { translation.arrived.collect { arrived += it } }
        translation.follow(listOf(chapter(pages = 1))) { Manga.create() }
        advanceUntilIdle()

        changes.emit(Replan.Ended(setOf(ChapterKey(StoredType.MANGA, 7))))
        advanceUntilIdle()

        (arrived.size to subjectsMade) shouldBe (3 to 2)
        scope.cancel()
    }

    // The reason moves in place as the models do; a page found not kept after it says the new one, not the one the
    // chapter began with, so a failed download shows Retry
    @Test
    fun `a page not kept after the models moved on says where they are now`() = runTest {
        val scope = CoroutineScope(coroutineContext + Job())
        models.value = ModelsState.DOWNLOADING
        kept = mapOf(0 to byteArrayOf(5))
        val translation = pages(translator(), scope)
        val chapter = chapter(pages = 2).also { it.pages!![1].status = Page.State.Queue }
        translation.follow(listOf(chapter)) { Manga.create() }
        advanceUntilIdle()
        models.value = ModelsState.FAILED
        changes.emit(Replan.Type(StoredType.MANGA))
        advanceUntilIdle()

        chapter.pages!![1].status = Page.State.Ready
        advanceUntilIdle()

        translation.statusOf(7).first() shouldBe
            TranslationStatus.Original(TranslationStatus.Reason.MODELS_FAILED, partly = true)
        scope.cancel()
    }

    // Served its kept pages, a chapter says why as soon as a page turns out not kept, though its other pages are drawn and
    // one is still loading, through a run asking nothing as through its files alone
    @ParameterizedTest(name = "page models here {0}")
    @ValueSource(booleans = [true, false])
    fun `a chapter served its kept pages says why as soon as a page is not kept`(modelsHere: Boolean) = runTest {
        val scope = CoroutineScope(coroutineContext + Job())
        if (!modelsHere) models.value = ModelsState.MISSING
        kept = mapOf(0 to byteArrayOf(5))
        val unready = TranslationStatus.Original(TranslationStatus.Reason.DOWNLOADING)
        val translator = translator(MangaPageTranslator.Plan.Skip(unready)).also {
            coEvery { it.plan(any(), any(), true) } returns run
        }
        val translation = pages(translator, scope)
        val chapter = chapter(pages = 3).also { it.pages!![2].status = Page.State.Queue }

        translation.follow(listOf(chapter)) { Manga.create() }
        advanceUntilIdle()

        translation.statusOf(7).first() shouldBe unready.copy(partly = true)
        scope.cancel()
    }

    // A change to what decides no kept page (names, checks, the engines) runs the chapter again with its pages left drawn
    @Test
    fun `a change that keeps a chapter's pages runs it again with them left drawn`() = runTest {
        val scope = CoroutineScope(coroutineContext + Job())
        kept = mapOf(0 to byteArrayOf(5))
        val translator = translator()
        val translation = pages(translator, scope)
        val arrived = mutableListOf<PageId>()
        scope.launch { translation.arrived.collect { arrived += it } }
        translation.follow(listOf(chapter(pages = 1))) { Manga.create() }
        advanceUntilIdle()

        coEvery { translator.plan(any(), any()) } coAnswers { stamped(run.copy(checks = true)) }
        changes.emit(Replan.All)
        advanceUntilIdle()

        (arrived to subjectsMade) shouldBe (listOf(PageId(7, 0)) to 2)
        scope.cancel()
    }

    // A run asking nothing fails no chapter: a page whose kept file cannot be read leaves it saying why
    @Test
    fun `a run asking nothing with a page it cannot read says why rather than failed`() = runTest {
        val scope = CoroutineScope(coroutineContext + Job())
        kept = mapOf(0 to byteArrayOf(5))
        keptUnreadable = setOf(1)
        val unready = TranslationStatus.Original(TranslationStatus.Reason.DOWNLOADING)
        val translator = translator(MangaPageTranslator.Plan.Skip(unready)).also {
            coEvery { it.plan(any(), any(), true) } returns run
        }
        val translation = pages(translator, scope)

        translation.follow(listOf(chapter(pages = 2))) { Manga.create() }
        advanceUntilIdle()

        translation.statusOf(7).first() shouldBe unready.copy(partly = true)
        scope.cancel()
    }

    // The page models landing while the engine is still not ready lets the chapter run asking nothing
    @Test
    fun `the page models landing while the engine is not ready starts a run asking nothing`() = runTest {
        val scope = CoroutineScope(coroutineContext + Job())
        models.value = ModelsState.MISSING
        val unready = TranslationStatus.Original(TranslationStatus.Reason.DOWNLOADING)
        val translator = translator(MangaPageTranslator.Plan.Skip(unready)).also {
            coEvery { it.plan(any(), any(), true) } coAnswers { stamped(run) }
        }
        val translation = pages(translator, scope)
        translation.follow(listOf(chapter(pages = 1))) { Manga.create() }
        advanceUntilIdle()
        val before = subjectsMade

        models.value = ModelsState.READY
        changes.emit(Replan.Type(StoredType.MANGA))
        advanceUntilIdle()

        (before to subjectsMade) shouldBe (0 to 1)
        scope.cancel()
    }

    // Every page kept and drawn, the models moving on says nothing: the chapter is translated
    @Test
    fun `a chapter served every page kept stays translated as the models move on`() = runTest {
        val scope = CoroutineScope(coroutineContext + Job())
        models.value = ModelsState.MISSING
        kept = mapOf(0 to byteArrayOf(5))
        val translation = pages(translator(), scope)
        translation.follow(listOf(chapter(pages = 1))) { Manga.create() }
        advanceUntilIdle()

        models.value = ModelsState.DOWNLOADING
        changes.emit(Replan.Type(StoredType.MANGA))
        advanceUntilIdle()

        (translation.statusOf(7).first() is TranslationStatus.Translated) shouldBe true
        scope.cancel()
    }

    // A page whose neighbour cannot be read is no page kept, as one that cannot be read itself
    @Test
    fun `a chapter served its kept pages with a page whose neighbour cannot be read says why`() = runTest {
        val scope = CoroutineScope(coroutineContext + Job())
        models.value = ModelsState.MISSING
        kept = mapOf(0 to byteArrayOf(5), 1 to byteArrayOf(6))
        neighbourUnreadable = setOf(1)
        val translation = pages(translator(), scope)

        translation.follow(listOf(chapter(pages = 2))) { Manga.create() }
        advanceUntilIdle()

        translation.statusOf(7).first() shouldBe
            TranslationStatus.Original(TranslationStatus.Reason.MODELS_MISSING, partly = true)
        scope.cancel()
    }

    // A kept page drawn after one turned out not kept leaves the chapter saying why
    @Test
    fun `a kept page drawn after one not kept leaves the chapter saying why`() = runTest {
        val scope = CoroutineScope(coroutineContext + Job())
        models.value = ModelsState.MISSING
        kept = mapOf(1 to byteArrayOf(6))
        val translation = pages(translator(), scope)
        val chapter = chapter(pages = 2).also { it.pages!![1].status = Page.State.Queue }
        translation.follow(listOf(chapter)) { Manga.create() }
        advanceUntilIdle()

        chapter.pages!![1].status = Page.State.Ready
        advanceUntilIdle()

        translation.statusOf(7).first() shouldBe
            TranslationStatus.Original(TranslationStatus.Reason.MODELS_MISSING, partly = true)
        scope.cancel()
    }

    // A page drawn anew with nothing to letter is its original: the page drawn before is no longer shown over it
    @Test
    fun `a page drawn anew with nothing to letter shows its original again`() = runTest {
        val scope = CoroutineScope(coroutineContext + Job())
        models.value = ModelsState.MISSING
        kept = mapOf(0 to byteArrayOf(5))
        val translation = pages(translator(), scope)
        val chapter = chapter(pages = 1)
        translation.follow(listOf(chapter)) { Manga.create() }
        advanceUntilIdle()

        kept = mapOf(0 to ByteArray(0))
        models.value = ModelsState.READY
        changes.emit(Replan.Type(StoredType.MANGA))
        advanceUntilIdle()

        drawn(translation, chapter) shouldBe listOf<List<Byte>?>(null)
        scope.cancel()
    }

    @Test
    fun `a page whose file is since one of spots alone shows its original`() = runTest {
        val scope = CoroutineScope(coroutineContext + Job())
        models.value = ModelsState.MISSING
        kept = mapOf(0 to byteArrayOf(5))
        val translation = pages(translator(), scope)
        val chapter = chapter(pages = 1)
        translation.follow(listOf(chapter)) { Manga.create() }
        advanceUntilIdle()

        kept = mapOf(0 to PageMarks.spots(1))

        drawn(translation, chapter) shouldBe listOf<List<Byte>?>(null)
        scope.cancel()
    }

    // Served its kept pages while the models were away, it goes on as any chapter once they land
    @Test
    fun `a chapter served its kept pages runs once the page models land`() = runTest {
        val scope = CoroutineScope(coroutineContext + Job())
        models.value = ModelsState.MISSING
        val translation = pages(translator(), scope)
        val chapter = chapter(pages = 1)
        translation.follow(listOf(chapter)) { Manga.create() }
        advanceUntilIdle()

        models.value = ModelsState.READY
        changes.emit(Replan.Type(StoredType.MANGA))
        advanceUntilIdle()

        drawn(translation, chapter) shouldBe listOf(listOf<Byte>(9, 0))
        scope.cancel()
    }

    // With the page models here and only the engine's model away, a page a draw change outdated is drawn again from its
    // record for free: the chapter runs asking nothing, as the CBZ export does; until a kept page is drawn it says why
    @ParameterizedTest(name = "page models here {0}: runs {1}")
    @CsvSource("true, 1", "false, 0")
    fun `with only the engine not ready a chapter runs asking nothing, saying why until a page is drawn`(
        modelsHere: Boolean,
        runsMade: Int,
    ) = runTest {
        val scope = CoroutineScope(coroutineContext + Job())
        if (!modelsHere) models.value = ModelsState.MISSING
        val unready = TranslationStatus.Original(TranslationStatus.Reason.DOWNLOADING)
        val translator = translator(MangaPageTranslator.Plan.Skip(unready)).also {
            coEvery { it.plan(any(), any(), true) } returns run
        }
        val translation = pages(translator, scope)
        val chapter = chapter(pages = 1).also { it.pages!!.single().status = Page.State.Queue }

        translation.follow(listOf(chapter)) { Manga.create() }
        advanceUntilIdle()

        (translation.statusOf(7).first() to subjectsMade) shouldBe (unready to runsMade)
        scope.cancel()
    }

    // A kept page drawn while the models were away stays drawn as they land, and the chapter runs once
    @Test
    fun `a kept page stays drawn as the page models land, and the chapter runs once`() = runTest {
        val scope = CoroutineScope(coroutineContext + Job())
        models.value = ModelsState.MISSING
        kept = mapOf(0 to byteArrayOf(5))
        val translation = pages(translator(), scope)
        val arrived = mutableListOf<PageId>()
        scope.launch { translation.arrived.collect { arrived += it } }
        translation.follow(listOf(chapter(pages = 1))) { Manga.create() }
        advanceUntilIdle()

        models.value = ModelsState.READY
        changes.emit(Replan.Type(StoredType.MANGA))
        advanceUntilIdle()

        (arrived to subjectsMade) shouldBe (listOf(PageId(7, 0)) to 1)
        scope.cancel()
    }

    @Test
    fun `a chapter waiting on a download that fails says so, rather than waiting on it for good`() = runTest {
        val scope = CoroutineScope(coroutineContext + Job())
        models.value = ModelsState.DOWNLOADING
        val translation = pages(translator(), scope)
        translation.follow(listOf(chapter(pages = 1))) { Manga.create() }
        advanceUntilIdle()

        models.value = ModelsState.FAILED
        changes.emit(Replan.Type(StoredType.MANGA))
        advanceUntilIdle()

        translation.statusOf(7).first() shouldBe TranslationStatus.Original(TranslationStatus.Reason.MODELS_FAILED)
        scope.cancel()
    }

    @Test
    fun `an engine that charges draws only kept pages until Translate, then reads the rest`() = runTest {
        val scope = CoroutineScope(coroutineContext + Job())
        kept = mapOf(0 to byteArrayOf(5))
        val translation = pages(translator(run.copy(payees = chargingPayees)), scope)
        val chapter = chapter(pages = 2)

        translation.follow(listOf(chapter)) { Manga.create() }
        advanceUntilIdle()
        val before = translation.statusOf(7).first() to chapter.pages!!.map { translation.image(it) != null }
        translation.ask(7)
        translation.follow(listOf(chapter)) { Manga.create() }
        advanceUntilIdle()

        before shouldBe
            (TranslationStatus.Original(TranslationStatus.Reason.NOT_ASKED, partly = true) to listOf(true, false))
        chapter.pages!!.map { translation.image(it) != null } shouldBe listOf(true, true)
        scope.cancel()
    }

    // A page looked up slowly is neither kept nor missing yet, so a chapter translated whole is never called unfinished
    @ParameterizedTest(name = "pages kept {0} of 2: then {1}")
    @CsvSource("2, TRANSLATED", "1, NOT_ASKED partly")
    fun `a chapter nobody asked for says nothing of its pages while they are looked up`(keeps: Int, then: String) =
        runTest {
            val scope = CoroutineScope(coroutineContext + Job())
            kept = (0 until keeps).associateWith { byteArrayOf(5) }
            keptLookUps = CompletableDeferred()
            onDevice = OwnLoader(image = 0, count = 2)
            val translation = pages(translator(run.copy(payees = chargingPayees)), scope)
            val chapter = chapter(pages = 2).apply { pageLoader = OwnLoader(image = 0) }

            translation.follow(listOf(chapter)) { Manga.create() }
            advanceUntilIdle()
            val before = said(translation)
            keptLookUps!!.complete(Unit)
            advanceUntilIdle()

            before shouldBe "CHECKING partly"
            said(translation) shouldBe then
            scope.cancel()
        }

    @Test
    fun `a chapter found short says nothing again while a change has its pages looked up anew`() = runTest {
        val scope = CoroutineScope(coroutineContext + Job())
        kept = mapOf(0 to byteArrayOf(5))
        onDevice = OwnLoader(image = 0, count = 2)
        val paid = run.copy(payees = chargingPayees)
        val translator = translator(paid)
        val translation = pages(translator, scope)
        val chapter = chapter(pages = 2).apply { pageLoader = OwnLoader(image = 0) }
        translation.follow(listOf(chapter)) { Manga.create() }
        advanceUntilIdle()
        val before = said(translation)

        keptLookUps = CompletableDeferred()
        coEvery { translator.plan(any(), any()) } coAnswers { stamped(paid.copy(engine = "Renamed")) }
        changes.emit(Replan.All)
        advanceUntilIdle()
        val anew = said(translation)
        keptLookUps!!.complete(Unit)
        advanceUntilIdle()

        listOf(before, anew) shouldBe listOf("NOT_ASKED partly", "CHECKING partly")
        scope.cancel()
    }

    @Test
    fun `a chapter on the device waits for Translate from its first page found missing`() = runTest {
        val scope = CoroutineScope(coroutineContext + Job())
        keptLookUps = CompletableDeferred()
        onDevice = OwnLoader(image = 0, count = 2)
        val translation = pages(translator(run.copy(payees = chargingPayees)), scope)
        val chapter = chapter(pages = 2).apply { pageLoader = OwnLoader(image = 0) }

        translation.follow(listOf(chapter)) { Manga.create() }
        advanceUntilIdle()
        val before = said(translation)
        keptLookUps!!.complete(Unit)
        advanceUntilIdle()

        before shouldBe "NOT_ASKED"
        scope.cancel()
    }

    @Test
    fun `a look-up that breaks off leaves its chapter waiting for Translate`() = runTest {
        val scope = CoroutineScope(coroutineContext + Job())
        kept = mapOf(0 to byteArrayOf(5))
        keptLookUps = CompletableDeferred<Unit>().apply { completeExceptionally(IllegalStateException("broken")) }
        onDevice = OwnLoader(image = 0, count = 2)
        // A run's failure is its own there, as on the app's scope
        val supervised = CoroutineScope(coroutineContext + SupervisorJob())
        val translation = pages(translator(run.copy(payees = chargingPayees)), scope, appScope = supervised)
        val chapter = chapter(pages = 2).apply { pageLoader = OwnLoader(image = 0) }

        translation.follow(listOf(chapter)) { Manga.create() }
        advanceUntilIdle()

        said(translation) shouldBe "NOT_ASKED partly"
        supervised.cancel()
        scope.cancel()
    }

    // Its saved copy holds one page fewer than the reader has
    @Test
    fun `a chapter whose pages cannot be looked up is said to wait for Translate`() = runTest {
        val scope = CoroutineScope(coroutineContext + Job())
        onDevice = OwnLoader(image = 0, count = 1)
        val translation = pages(translator(run.copy(payees = chargingPayees)), scope)
        val chapter = chapter(pages = 2).apply { pageLoader = OwnLoader(image = 0) }

        translation.follow(listOf(chapter)) { Manga.create() }
        advanceUntilIdle()

        said(translation) shouldBe "NOT_ASKED"
        scope.cancel()
    }

    // Its other page fails to load, so its look-up never ends
    @ParameterizedTest(name = "first page kept {0}: {1}")
    @CsvSource("true, NOT_ASKED partly", "false, NOT_ASKED")
    fun `an online chapter waits for Translate from the start, whatever its first page gives`(
        isKept: Boolean,
        says: String,
    ) = runTest {
        val scope = CoroutineScope(coroutineContext + Job())
        if (isKept) kept = mapOf(0 to byteArrayOf(5)) else keptUnreadable = setOf(0)
        val translation = pages(translator(run.copy(payees = chargingPayees)), scope)
        val chapter = chapter(pages = 2).apply { pages!![1].status = Page.State.Error(Exception("offline")) }

        translation.follow(listOf(chapter)) { Manga.create() }
        advanceUntilIdle()

        said(translation) shouldBe says
        scope.cancel()
    }

    // Translate again, then Clear translations while its first page is drawn
    @Test
    fun `a run refused after every page was found kept offers Translate`() = runTest {
        val scope = CoroutineScope(coroutineContext + Job())
        kept = mapOf(0 to byteArrayOf(5), 1 to byteArrayOf(6))
        onDevice = OwnLoader(image = 0, count = 2)
        val translation = pages(translator(run.copy(payees = chargingPayees)), scope)
        val chapter = chapter(pages = 2).apply { pageLoader = OwnLoader(image = 0) }
        translation.follow(listOf(chapter)) { Manga.create() }
        advanceUntilIdle()
        val whole = said(translation)
        kept = emptyMap()
        val held = CompletableDeferred<Unit>()
        draws = 0 to held
        translation.ask(7)
        translation.follow(listOf(chapter)) { Manga.create() }
        advanceUntilIdle()
        storage.clear()
        written.clear()
        held.complete(Unit)
        advanceUntilIdle()

        listOf(whole, line(translation)) shouldBe listOf("TRANSLATED", "NOT_ASKED")
        scope.cancel()
    }

    // Its saved copy is opened before any page of it can be looked up
    @Test
    fun `a chapter on the device says nothing while its saved copy is opened`() = runTest {
        val scope = CoroutineScope(coroutineContext + Job())
        val opened = CompletableDeferred<Unit>()
        coEvery { devicePages.open(any(), any()) } coAnswers {
            opened.await()
            OwnLoader(image = 0)
        }
        val translation = pages(translator(run.copy(payees = chargingPayees)), scope)
        val chapter = chapter(pages = 1).apply { pageLoader = OwnLoader(image = 0) }

        translation.follow(listOf(chapter)) { Manga.create() }
        advanceUntilIdle()
        val before = said(translation)
        opened.complete(Unit)
        advanceUntilIdle()

        listOf(before, said(translation)) shouldBe listOf("CHECKING", "NOT_ASKED")
        scope.cancel()
    }

    private suspend fun said(translation: MangaReaderPages) =
        when (val status = translation.statusOf(7).first()) {
            is TranslationStatus.Original -> status.reason.name + if (status.partly) " partly" else ""
            else -> "TRANSLATED"
        }

    @Test
    fun `an engine that starts charging after the plan stops the chapter, which draws its kept pages and asks`() =
        runTest {
            val scope = CoroutineScope(coroutineContext + Job())
            kept = mapOf(0 to byteArrayOf(5))
            chargingNow = true
            val translation = pages(translator(run), scope)
            val chapter = chapter(pages = 2)

            translation.follow(listOf(chapter)) { Manga.create() }
            advanceUntilIdle()

            translation.statusOf(7).first() shouldBe
                TranslationStatus.Original(TranslationStatus.Reason.NOT_ASKED, partly = true)
            chapter.pages!!.map { translation.image(it) != null } shouldBe listOf(true, false)
            scope.cancel()
        }

    @ParameterizedTest(name = "shown waiting for Translate {0}: drawn again {1}")
    @CsvSource("true, true", "false, false")
    fun `a chapter the queue finishes is drawn again only where it was shown short of translated`(
        waiting: Boolean,
        again: Boolean,
    ) = runTest {
        val scope = CoroutineScope(coroutineContext + Job())
        // Waiting, an engine that charges drew only the page kept then; else the reader translated both itself
        kept = mapOf(0 to byteArrayOf(5))
        val translation = pages(translator(run.copy(payees = chargingPayees.takeIf { waiting })), scope)
        val chapter = chapter(pages = 2)
        translation.follow(listOf(chapter)) { Manga.create() }
        advanceUntilIdle()
        val arrived = mutableListOf<PageId>()
        scope.launch { translation.arrived.collect { arrived += it } }
        kept = mapOf(0 to byteArrayOf(5), 1 to byteArrayOf(6))
        // The queue recorded it as it finished it
        val _ = folder.finish(chapterKey, "en", null)

        changes.emit(Replan.Finished(ChapterKey(StoredType.MANGA, 7)))
        advanceUntilIdle()

        (arrived.isNotEmpty() to chapter.pages!!.map { translation.image(it) != null }) shouldBe
            (again to listOf(true, true))
        scope.cancel()
    }

    @ParameterizedTest(name = "queued while shown {0}")
    @ValueSource(booleans = [false, true])
    fun `a chapter a tap queued is translated in the open reader under an engine that charges`(whileShown: Boolean) =
        runTest {
            val scope = CoroutineScope(coroutineContext + Job())
            val translation = pages(translator(run.copy(payees = chargingPayees)), scope)
            val chapter = chapter(pages = 2)
            val queued = mapOf(ChapterKey(StoredType.MANGA, 7) to TapAsk(chargingPayees))
            if (!whileShown) queuedAsks.value = queued

            translation.follow(listOf(chapter)) { Manga.create() }
            advanceUntilIdle()
            queuedAsks.value = queued
            advanceUntilIdle()

            chapter.pages!!.map { translation.image(it) != null } shouldBe listOf(true, true)
            scope.cancel()
        }

    // Chapter 8, where a tap on chapter 7 of its series counts for two more. The pages of one read online come only as the
    // reader turns to them, so it is counted as it is opened
    @ParameterizedTest(name = "{0}, on the device {1}, recorded whole {2}: counted {3}")
    @CsvSource(
        "open, true, false, true",
        "open, false, false, true",
        "next, true, false, true",
        "next, false, false, false",
        "next then open, false, false, true",
        "previous, true, false, false",
        "open, true, true, false",
    )
    fun `a tap on the series counts for the chapter opened and the next one ready`(
        place: String,
        local: Boolean,
        whole: Boolean,
        counted: Boolean,
    ) = runTest {
        val scope = CoroutineScope(coroutineContext + Job())
        val series = chapterKey.owner.address
        storage.taps.askAhead(chapterKey, setOf(series), chargingPayees, more = 2)
        recordedWhole = whole
        onDevice = OwnLoader(image = 3).takeIf { local }
        val read = chapterKey.copy(chapterId = 8, chapterUrl = "/c8")
        val planned = run.copy(chapter = read, text = run.text.copy(chapter = read), payees = chargingPayees)
        val translator = translator().apply {
            coEvery { plan(any(), any()) } coAnswers {
                stamped(
                    if (secondArg<Chapter>().id ==
                        8L
                    ) {
                        planned
                    } else {
                        MangaPageTranslator.Plan.Skip(TranslationStatus.Off)
                    },
                )
            }
        }
        val translation = pages(translator, scope)
        val other = chapter(pages = 1, id = 6)
        val chapter = chapter(pages = 1, id = 8).apply { pageLoader = OwnLoader(image = 0, isLocal = local) }

        if (place == "previous") translation.follow(listOf(other, chapter)) { Manga.create() }
        if (place.startsWith("next")) translation.follow(listOf(other, chapter), chapter) { Manga.create() }
        advanceUntilIdle()
        if (place.endsWith("open")) translation.follow(listOf(chapter)) { Manga.create() }
        advanceUntilIdle()

        (readAgain.size to storage.taps.left(StoredType.MANGA, series).first()) shouldBe
            (if (counted) 1 to 1 else 0 to 2)
        scope.cancel()
    }

    // The tap that paid for it is spent, and the one on its series is not to give it another
    @Test
    fun `a page gone from a chapter counted under a tap for more is not paid for again`() = runTest {
        val scope = CoroutineScope(coroutineContext + Job())
        val translation = pages(translator(run.copy(payees = chargingPayees)), scope)
        storage.taps.askAhead(chapterKey, setOf(chapterKey.owner.address), chargingPayees, more = 2)
        failingAt = mapOf(1 to ErrorCode.NETWORK_ERROR)
        val chapter = chapter(pages = 2)
        translation.follow(listOf(chapter)) { Manga.create() }
        advanceUntilIdle()
        written.clear()
        val _ = drawn(translation, chapter)
        advanceUntilIdle()
        val paid = readAgain.size

        translation.follow(emptyList()) { Manga.create() }
        translation.follow(listOf(chapter)) { Manga.create() }
        advanceUntilIdle()

        readAgain.size shouldBe paid
        scope.cancel()
    }

    @ParameterizedTest(name = "while the reader is open {0}")
    @ValueSource(booleans = [false, true])
    fun `another engine picked ends a tap for chapters to come, though no chapter is read`(open: Boolean) = runTest {
        val scope = CoroutineScope(coroutineContext + Job())
        val series = chapterKey.owner.address
        storage.taps.askAhead(chapterKey, setOf(series), chargingPayees, more = 2)
        if (!open) pickedPayees = Payees("another")
        val _ = pages(translator(), scope)
        runCurrent()
        pickedPayees = Payees("another")
        if (open) changes.emit(Replan.All)
        runCurrent()

        storage.taps.left(StoredType.MANGA, series).first() shouldBe 0
        scope.cancel()
    }

    @Test
    fun `an engine that charges offers Translate before an online chapter's pages have loaded`() = runTest {
        val scope = CoroutineScope(coroutineContext + Job())
        val translation = pages(translator(run.copy(payees = chargingPayees)), scope)
        // Online pages load only as the reader nears them, so this one is still queued
        val chapter = chapter(pages = 1).apply { pages!!.single().status = Page.State.Queue }

        translation.follow(listOf(chapter)) { Manga.create() }
        advanceUntilIdle()

        translation.statusOf(7).first() shouldBe TranslationStatus.Original(TranslationStatus.Reason.NOT_ASKED)
        scope.cancel()
    }

    @Test
    fun `each chapter of a merged series is planned under its own member, as the queue plans it`() = runTest {
        val scope = CoroutineScope(coroutineContext + Job())
        val planned = mutableListOf<Long>()
        val translator = translator().apply {
            coEvery { plan(any(), any()) } answers {
                planned += firstArg<Manga>().id
                MangaPageTranslator.Plan.Skip(TranslationStatus.Off)
            }
        }
        val translation = pages(translator, scope)
        val chapters = listOf(chapter(pages = 1, id = 7), chapter(pages = 1, id = 8))

        translation.follow(chapters) { Manga.create().copy(id = it.chapter.id - 6) }
        advanceUntilIdle()

        planned.sorted() shouldBe listOf(1L, 2L)
        scope.cancel()
    }

    @Test
    fun `a page the engine fails shows the chapter failed, with its reason, and no longer counted`() = runTest {
        val scope = CoroutineScope(coroutineContext + Job())
        failing = ErrorCode.NETWORK_ERROR
        val translation = pages(translator(), scope)

        translation.follow(listOf(chapter(pages = 2))) { Manga.create() }
        advanceUntilIdle()

        (translation.statusOf(7).first() to translation.progress(7).first()) shouldBe
            (TranslationStatus.Original(TranslationStatus.Reason.ENGINE_FAILED, ErrorCode.NETWORK_ERROR) to null)
        scope.cancel()
    }

    // A backup's model landing (a plan that changes) must not ask the paid engine again for a page it already failed on:
    // that waits for Retry
    @Test
    fun `a model landing leaves a failed chapter for Retry rather than asking its pages again`() = runTest {
        val scope = CoroutineScope(coroutineContext + Job())
        failing = ErrorCode.NETWORK_ERROR
        val translator = translator()
        val translation = pages(translator, scope)
        translation.follow(listOf(chapter(pages = 2))) { Manga.create() }
        advanceUntilIdle()

        coEvery { translator.plan(any(), any()) } coAnswers { stamped(run.copy(checks = true)) }
        changes.emit(Replan.Readiness)
        advanceUntilIdle()

        subjectsMade shouldBe 1
        scope.cancel()
    }

    @Test
    fun `a chapter the backup engine helped translate names both engines once its run ends`() = runTest {
        val scope = CoroutineScope(coroutineContext + Job())
        answeredBy = "Engine + Backup"
        val translation = pages(translator(), scope)

        translation.follow(listOf(chapter(pages = 2))) { Manga.create() }
        advanceUntilIdle()

        translation.statusOf(7).first() shouldBe TranslationStatus.Translated("Engine + Backup", "ja", "en")
        scope.cancel()
    }

    @Test
    fun `a page left partly unanswered shows the chapter incomplete, as the queue fails it`() = runTest {
        val scope = CoroutineScope(coroutineContext + Job())
        incomplete = setOf(1)
        val translation = pages(translator(), scope)

        translation.follow(listOf(chapter(pages = 2))) { Manga.create() }
        advanceUntilIdle()

        translation.statusOf(7).first() shouldBe
            TranslationStatus.Original(TranslationStatus.Reason.INCOMPLETE, partly = true)
        scope.cancel()
    }

    @Test
    fun `a chapter the reader already let go is not translated`() = runTest {
        val scope = CoroutineScope(coroutineContext + Job())
        val translation = pages(translator(), scope)
        val chapter = chapter(pages = 1).apply { pageLoader = null }

        translation.follow(listOf(chapter)) { Manga.create() }
        advanceUntilIdle()

        partsMade shouldBe emptyList()
        scope.cancel()
    }

    // The reader's own page reads as 0, the device's as 42
    @ParameterizedTest(name = "reader's pages on the device {0}: read again as {1}, its own loader recycled {2}")
    @CsvSource(
        "true, 42, true",
        "false, 0, false",
    )
    fun `a closed reader's run reads a page again from where the reader read it, never the reader's loader`(
        readerOnDevice: Boolean,
        readAs: Byte,
        recycled: Boolean,
    ) = runTest {
        val scope = CoroutineScope(coroutineContext + Job())
        reads = CompletableDeferred()
        val own = OwnLoader(image = 42).also { onDevice = it }
        val translation = pages(translator(), scope)
        val chapter = chapter(pages = 1).apply { pageLoader = OwnLoader(image = 0, isLocal = readerOnDevice) }
        translation.follow(listOf(chapter)) { Manga.create() }
        advanceUntilIdle()

        scope.cancel()
        advanceUntilIdle()
        val recycledWhileReading = own.isRecycled
        reads!!.complete(Unit)
        advanceUntilIdle()

        recycledWhileReading shouldBe false
        readAgain shouldBe listOf(listOf(readAs))
        own.isRecycled shouldBe recycled
    }

    @Test
    fun `a batch still running when the original is asked for lands nothing after it`() = runTest {
        val scope = CoroutineScope(coroutineContext + Job())
        reads = CompletableDeferred()
        val translation = pages(translator(), scope)
        val chapter = chapter(pages = 1)

        translation.follow(listOf(chapter)) { Manga.create() }
        advanceUntilIdle()
        translation.reset()
        reads!!.complete(Unit)
        advanceUntilIdle()

        translation.image(chapter.pages!!.single()) shouldBe null
        scope.cancel()
    }

    // The chapter is followed under manga 1, its own member
    @ParameterizedTest(name = "{0}, plan changed {1}: drawn again {2}")
    @CsvSource(
        "every chapter, true, true",
        "every chapter, false, false",
        "every manga chapter, true, true",
        "every novel chapter, true, false",
        "its own series, true, true",
        "another series, true, false",
    )
    fun `a change runs again only a chapter it reaches whose plan it changed`(
        reached: String,
        changed: Boolean,
        again: Boolean,
    ) = runTest {
        val scope = CoroutineScope(coroutineContext + Job())
        val translator = translator()
        val translation = pages(translator, scope)
        val chapter = chapter(pages = 1)
        translation.follow(listOf(chapter)) { Manga.create().copy(id = 1) }
        advanceUntilIdle()
        val arrived = mutableListOf<PageId>()
        scope.launch { translation.arrived.collect { arrived += it } }
        // A new font is a new decision, which decides every page
        if (changed) coEvery { translator.plan(any(), any()) } returns run.copy(font = "Serif.ttf", decision = "serif")

        changes.emit(
            when (reached) {
                "every chapter" -> Replan.All
                "every manga chapter" -> Replan.Type(StoredType.MANGA)
                "every novel chapter" -> Replan.Type(StoredType.NOVELS)
                "its own series" -> Replan.Series(EntryId.Manga(1))
                else -> Replan.Series(EntryId.Manga(2))
            },
        )
        advanceUntilIdle()

        (arrived.isNotEmpty() to (translation.image(chapter.pages!!.single()) != null)) shouldBe (again to true)
        scope.cancel()
    }

    // Retry pays for the page cut off again, so a later page's lost connection does not stand in its place. The text
    // engine charges either way
    @ParameterizedTest(name = "reader charging {0}: {1}")
    @CsvSource("true, CUT_OFF", "false, NETWORK_ERROR")
    fun `a paid page cut off is why its chapter failed, whatever failed after it`(charges: Boolean, why: ErrorCode) =
        runTest {
            val scope = CoroutineScope(coroutineContext + Job())
            failingAt = mapOf(0 to ErrorCode.CUT_OFF, 1 to ErrorCode.NETWORK_ERROR)
            readsImages = mockk { every { chargesPerUse } returns charges }
            val translation = pages(translator(run.copy(payees = chargingPayees)), scope)
            translation.ask(7)

            translation.follow(listOf(chapter(pages = 2))) { Manga.create() }
            advanceUntilIdle()

            translation.statusOf(7).first() shouldBe
                TranslationStatus.Original(TranslationStatus.Reason.ENGINE_FAILED, why)
            scope.cancel()
        }

    private companion object {
        @JvmStatic
        fun deletedThen(): List<Arguments> {
            val changes = listOf(
                "a setting changes",
                "a draw setting changes",
                "the reader leaves it and returns",
                "its series is switched off and on",
            )
            val deletes = listOf("Clear", "Delete").flatMap { ended ->
                changes.flatMap { then ->
                    listOf(
                        Arguments.of(ended, "before", then, 6..6, 1, "NOT_ASKED"),
                        Arguments.of(ended, "during, its run still out", then, 4..6, 1, "NOT_ASKED"),
                        Arguments.of(ended, "during, its run over first", then, 4..6, 1, "NOT_ASKED"),
                        Arguments.of(ended, "after", then, 12..12, 2, "translated"),
                    )
                }
            }
            return deletes + changes.flatMap { then ->
                listOf(
                    Arguments.of("Translate again", "before", then, 6..6, 1, "NOT_ASKED"),
                    Arguments.of("Translate again", "after", then, 12..12, 2, "translated"),
                )
            }
        }
    }
}
