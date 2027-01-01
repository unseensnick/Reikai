package reikai.translate

import androidx.compose.material3.SnackbarHostState
import eu.kanade.domain.manga.interactor.SetMangaViewerFlags
import eu.kanade.tachiyomi.source.Source
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.toList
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
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.MethodSource
import reikai.domain.db.PassThroughTransactions
import reikai.domain.entry.EntryId
import reikai.domain.library.StoredType
import reikai.domain.manga.MergedChapterProvider
import reikai.domain.merge.ChapterUnit
import reikai.domain.merge.MergeScope
import reikai.domain.novel.NovelRepository
import reikai.domain.novel.NovelTranslation
import reikai.domain.novel.interactor.GetNextNovelChapter
import reikai.domain.novel.interactor.NovelGroupChapters
import reikai.domain.novel.interactor.SetNovelViewerFlags
import reikai.domain.novel.model.Novel
import reikai.domain.novel.model.NovelChapter
import reikai.domain.translate.FakeEntryTranslationSettings
import reikai.domain.translate.FakeEpochFiles
import reikai.domain.translate.FakeGlossaryRepository
import reikai.domain.translate.GlossaryTerm
import reikai.domain.translate.MemoryTranslationCache
import reikai.domain.translate.NoPendingCarries
import reikai.domain.translate.RenewedChapter
import reikai.domain.translate.TranslationFilesStub
import reikai.domain.translate.TranslationPreferences
import reikai.domain.translate.TranslationPrompt
import reikai.domain.translate.TranslationSwitch
import reikai.novel.content.NovelChapterContent
import reikai.novel.source.NovelSource
import reikai.presentation.recents.EmittingPreferenceStore
import reikai.presentation.translate.ChapterTranslationVerbs
import reikai.translate.TranslationPlanning.Companion.BILLED_TOGETHER
import reikai.translate.engine.EngineSelection
import reikai.translate.engine.Readiness
import reikai.translate.engine.ReadsImages
import reikai.translate.engine.Spending
import reikai.translate.engine.TranslationEngine
import reikai.translate.engine.TranslationResult
import reikai.translate.page.DeviceChapterRuns
import reikai.translate.page.MangaPageTranslator
import reikai.translate.page.MangaQueueSubject
import reikai.util.mockIoDispatcher
import reikai.util.resetIoDispatcher
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.repository.MangaRepository
import tachiyomi.domain.source.model.StubSource
import tachiyomi.domain.source.service.SourceManager
import kotlin.time.Instant

/** What the details page's and the library's translation actions do with the chapters a user picked, either type. */
class TranslationActionsTest {

    // What the app scope's work runs in, so the real service and queue below stand on virtual time
    private val scope = TestScope()

    /** A storage folder that lists what it was told to delete. */
    private class Folder : TranslationFilesStub() {
        val deleted = mutableListOf<TranslatedChapter>()
        override suspend fun read(chapter: TranslatedChapter, to: String) = emptyMap<String, String>()
        override suspend fun write(chapter: TranslatedChapter, to: String, entries: Map<String, String>) = true
        override suspend fun delete(chapters: List<TranslatedChapter>): Boolean {
            onDelete()
            deleted += chapters
            return !stays
        }

        override suspend fun clearAll(): Boolean {
            onDelete()
            return !stays
        }

        var finished = false
        override suspend fun finished(chapters: List<TranslatedChapter>, to: String) =
            chapters.filter { finished || it.chapterId in whole }.associate { it.chapterId to "" }

        // The chapters recorded translated whole where not all are
        var whole = emptySet<Long>()

        var onDelete: () -> Unit = {}
        var stays = false
    }

    private class Store : TranslationQueueStore {
        var saved = emptyList<QueueEntry>()
        var works = true
        override suspend fun load() = emptyList<QueueEntry>()
        override suspend fun save(entries: List<QueueEntry>) = works.also { if (it) saved = entries }
    }

    private var engine: TranslationEngine? = null
    private var backup: TranslationEngine? = null
    private var pageReader: TranslationEngine? = null
    private val preferences = TranslationPreferences(EmittingPreferenceStore()).apply {
        enabled().set(true)
        targetLanguage().set("en")
        sourceLanguage().set("ko")
    }
    private val cache = MemoryTranslationCache()
    private val folder = Folder()

    // The chapters whose text or pages a plan went on to read
    private val planned = mutableListOf<Long>()
    private val prepared = mockk<PreparedChapters> {
        coEvery { of(any()) } answers {
            planned += firstArg<NovelChapter>().id
            NovelChapterContent("<p>가나</p>", isPlainText = false)
        }
    }
    private val groupChapters = mockk<GetNextNovelChapter> {
        // Series 2 merged with series 3, as the manga below
        coEvery { groupChapters(any()) } answers {
            if (firstArg<Long>() == 1L) {
                NovelGroupChapters(listOf(chapter(12, 1)))
            } else if (firstArg<Long>() in setOf(2L, 3L)) {
                val pooled = listOf(chapter(40, 2), chapter(41, 3))
                NovelGroupChapters(pooled.take(1), listOf(ChapterUnit(40, 0, 0), ChapterUnit(41, 0, 1)), pooled)
            } else {
                NovelGroupChapters(emptyList())
            }
        }
    }

    // Series 1 shown as its original, series 2 translated, of both types
    private val novelOff = Novel.create().copy(id = 1, viewerFlags = NovelTranslation.flagOf(false), url = "/n1")
    private val novelOn = Novel.create().copy(
        id = 2,
        source = "2",
        viewerFlags = NovelTranslation.flagOf(true),
        url = "/n2",
    )
    private val novelSibling = Novel.create().copy(id = 3, source = "3", url = "/n3")
    private val mangaOff = Manga.create().copy(id = 1, viewerFlags = TranslationSwitch.flagOf(false), url = "/m1")
    private val mangaOn = Manga.create().copy(
        id = 2,
        source = 2,
        viewerFlags = TranslationSwitch.flagOf(true),
        url = "/m2",
    )

    // Series 2 merged with series 3, whose copy of chapter 40 (41) is the one on the device
    private val sibling = Manga.create().copy(id = 3, source = 3, url = "/m3")
    private val mergedRow = Chapter.create().copy(id = 40, mangaId = 2, url = "/c40", name = "Chapter 40")
    private val unmerged = Chapter.create().copy(id = 12, mangaId = 1, url = "/c12", name = "Chapter 12")
    private val copyOnDevice =
        Chapter.create().copy(id = 41, mangaId = 3, url = "/c41", name = "Chapter 41", sourceOrder = 41)

    // Each series as stored, so a switch turned on is read back as the app would
    private val novelRows = listOf(novelOff, novelOn, novelSibling).associateByTo(mutableMapOf()) { it.id }
    private val mangaRows = listOf(mangaOff, mangaOn, sibling).associateByTo(mutableMapOf()) { it.id }
    private val novelRepository = mockk<NovelRepository> {
        coEvery { getByIds(any()) } answers { firstArg<List<Long>>().mapNotNull(novelRows::get) }
        coEvery { getById(any()) } answers { novelRows[firstArg()] }
        coEvery { setViewerFlags(any(), any(), any()) } answers {
            val row = novelRows.getValue(firstArg())
            novelRows[row.id] = row.copy(viewerFlags = masked(row.viewerFlags, secondArg(), thirdArg()))
            true
        }
    }
    private val mangaRepository = mockk<MangaRepository> {
        coEvery { getMangaByIds(any()) } answers { firstArg<List<Long>>().mapNotNull(mangaRows::get) }
        coEvery { getMangaById(any()) } answers { mangaRows.getValue(firstArg()) }
        coEvery { setViewerFlags(any(), any(), any()) } answers {
            val row = mangaRows.getValue(firstArg())
            mangaRows[row.id] = row.copy(viewerFlags = masked(row.viewerFlags, secondArg(), thirdArg()))
            true
        }
    }

    private fun masked(flags: Long, set: Long, mask: Long) = (flags and mask.inv()) or (set and mask)

    // How often a tap gave the engines' failed models another try
    private var retried = 0
    private val engines = object : EngineSelection {
        override fun retryModels() {
            retried++
        }

        override fun selected() = engine

        override fun backup() = backup

        override fun imageReader() = pageReader
    }

    private val storage = TranslationStorage(cache, folder, NoPendingCarries)

    private lateinit var runs: TranslationRun

    private val glossary = FakeGlossaryRepository()

    // The settings it watches bind to IO as it is built, and read there they would race what a test sets
    private val service = try {
        mockIoDispatcher(StandardTestDispatcher(scope.testScheduler))
        val settings = FakeEntryTranslationSettings()
        val seriesSettings = SeriesTranslationSettings(settings, FakeEpochFiles(), PassThroughTransactions)
        val translator =
            ChapterTranslator(scope, storage, FakeSpellings(glossary), EchoedAnswers { null }, PaidRequests())
        val names = ChapterNameTranslation(preferences, planning(), seriesSettings, translator, storage) { null }
        val unidentified = LanguageDetector { null }
        ChapterTranslationService(
            preferences,
            engines,
            translator,
            storage,
            novelRepository,
            SeriesLanguage(
                preferences,
                seriesSettings,
                mangaRepository,
                novelRepository,
                mockk(),
                mockk { coEvery { langOf(any()) } returns "ko" },
                mockk(),
                unidentified,
            ),
            settings,
            seriesSettings,
            glossary,
            unidentified,
            planning(),
            names,
            TranslationRun(scope, translator, storage, names).also { runs = it },
            mockk(relaxed = true),
            scope.backgroundScope,
        )
    } finally {
        resetIoDispatcher()
    }

    // Only chapter 10, and the merged row 40's copy 41, are on the device, and every series' source is there
    private var onDevice = setOf(10L, 41L)
    private var installed = setOf("1", "2", "3")

    // Installed, but its plugin did not load
    private var failed = emptySet<String>()

    // How often a source was looked up, which waits for the plugins or the extensions, and what one waits for
    private var sourcesAsked = 0
    private var sourcesLoading: CompletableDeferred<Unit>? = null
    private suspend fun askSources() {
        sourcesAsked++
        sourcesLoading?.await()
    }
    private val mangaSources = mockk<SourceManager> {
        coEvery { getOrStub(any()) } coAnswers {
            askSources()
            val id = firstArg<Long>()
            if ("$id" in installed) mockk<Source>() else StubSource(id, "", "")
        }
    }

    private val novels = NovelQueueSubject(
        // Chapter 10 of series 3, which follows its type's default
        chapters = mockk {
            coEvery { getById(10) } returns chapter(10, 3)
            coEvery { getById(40) } returns chapter(40, 2)
            coEvery { getById(41) } returns chapter(41, 3)
            coEvery { getByNovelIds(listOf(2L)) } returns mapOf(2L to listOf(chapter(40, 2), chapter(42, 2)))
        },
        prepared = prepared,
        service = service,
        novels = novelRepository,
        setFlags = SetNovelViewerFlags(novelRepository),
        downloads = mockk {
            every { downloadedChapterIds(any<Novel>(), any()) } answers
                { secondArg<List<NovelChapter>>().map { it.id }.filter { it in onDevice }.toSet() }
        },
        groupChapters = groupChapters,
        preferences = preferences,
        sources = mockk {
            coEvery { this@mockk.get(any()) } coAnswers {
                askSources()
                mockk<NovelSource>().takeIf { firstArg<String>() in installed }
            }
            coEvery { hasInstalled(any()) } coAnswers {
                askSources()
                firstArg<String>() in installed + failed
            }
        },
        mergeManager = mockk { coEvery { computeRelatedIds(any()) } returns longArrayOf(2, 3) },
    )

    private var mangaPlan: MangaPageTranslator.Plan = MangaPageTranslator.Plan.Skip(TranslationStatus.Off)
    private val pageTranslator = mockk<MangaPageTranslator> {
        coEvery { plan(any(), any()) } answers {
            planned += secondArg<Chapter>().id
            mangaPlan
        }
        every { modelsReady() } returns true
    }

    private val manga = MangaQueueSubject(
        mangas = mangaRepository,
        chapters = mockk {
            coEvery { getChapterById(10) } returns copyOnDevice.copy(id = 10)
            coEvery { getChapterById(40) } returns mergedRow
            coEvery { getChapterById(41) } returns copyOnDevice
            coEvery { getChaptersByMangaIds(listOf(2L)) } returns
                mapOf(2L to listOf(mergedRow, mergedRow.copy(id = 42, url = "/c42")))
        },
        downloadManager = mockk {
            every { getDownloadedChapterIds(any(), any()) } answers
                { firstArg<List<Chapter>>().map { it.id }.filterTo(HashSet()) { it in onDevice } }
        },
        deviceRuns = spyk(DeviceChapterRuns(mockk(), pageTranslator, runs)) {
            coEvery { run(any(), any(), any(), any()) } returns DeviceChapterRuns.Ran(emptyList(), 0)
        },
        translator = pageTranslator,
        preferences = preferences,
        setFlags = SetMangaViewerFlags(mangaRepository),
        mergedChapters = spyk(MergedChapterProvider(mockk(), mockk(), mangaSources, mockk(), mockk())) {
            coEvery { load(match { it.id == 1L }) } returns
                MergedChapterProvider.Group(mapOf(1L to mangaOff), listOf(unmerged), emptyMap())
            coEvery { load(match { it.id != 1L }) } answers {
                MergedChapterProvider.Group(
                    mangaById = listOf(mangaOn, sibling).associateBy { it.id },
                    chapters = listOf(mergedRow),
                    sourceNameByMangaId = emptyMap(),
                    stitch = listOf(ChapterUnit(40, unit = 0, copyOrder = 0), ChapterUnit(41, unit = 0, copyOrder = 1)),
                    pooledChapters = listOf(mergedRow, copyOnDevice),
                )
            }
        },
        mergeManager = mockk { coEvery { computeRelatedIds(any()) } returns longArrayOf(2, 3) },
    )

    // Its job never starts, so what a verb queued stays to be read
    private val store = Store()
    private val queue = TranslationQueue(
        listOf(novels, manga),
        store,
        pausedFlag = MutableStateFlow(false),
        runawayFlag = MutableStateFlow(false),
        saveScope = scope.backgroundScope,
        engines,
        payees = { null },
        isOn = { true },
        settingsVersion = { 0L },
        parallel = { 1 },
        taps = storage.taps,
        forgetSpent = storage::forgetSpent,
        wholeRun = service::wholeRun,
        startJob = {},
    )

    private fun queued() = queue.queued.value.map { Queued(it.series, it.chapterId, it.sourceOrder, it.agreed) }

    private data class Queued(val series: EntryId, val chapterId: Long, val sourceOrder: Long, val agreed: Payees?)

    private fun planning() = TranslationPlanning(
        preferences,
        engines,
        glossary,
        mockk(relaxed = true),
        FakeSpellings(glossary),
    )

    private fun actions() = TranslationActions(queue, service, planning(), preferences, listOf(novels, manga))

    private fun picked(id: Long, seriesId: Long) = PickedChapter(id, seriesId, id, "Chapter $id", "/c$id")

    private fun engine(name: String, charges: Boolean) =
        mockk<TranslationEngine>(relaxed = true, moreInterfaces = arrayOf(ReadsImages::class)) {
            every { chargesPerUse } returns charges
            every { this@mockk.name } returns name
            every { cacheKey } returns name
            coEvery { readiness(any(), any()) } returns Readiness.READY
        }

    /** Series [id]'s own switch as stored, null while it follows its type's default. */
    private fun ownSwitch(type: StoredType, id: Long) = TranslationSwitch.ofFlags(
        if (type == StoredType.NOVELS) novelRows.getValue(id).viewerFlags else mangaRows.getValue(id).viewerFlags,
    )

    // A failure falls through to the backup with no tap, so a backup that charges is named too, beside a main engine
    // that charges, and agreeing to one alone is no consent for both; a page reader is named first, and only for manga
    @ParameterizedTest(name = "{0}: picked {1}, backup {2}, reader {3}, check readings {4}: {5}, rereads {6}")
    @CsvSource(
        nullValues = ["null"],
        value = [
            "NOVELS, false, false, true, true, null, false",
            "NOVELS, true, false, false, false, Picked, false",
            "NOVELS, false, true, false, false, Backup, false",
            "NOVELS, true, true, false, false, Picked + Backup, false",
            "MANGA, false, false, true, false, Reader, false",
            "MANGA, true, false, true, false, Reader + Picked, false",
            "MANGA, false, false, true, true, Reader, true",
            "MANGA, true, false, false, true, Picked, false",
        ],
    )
    fun `Translate names every engine that would charge for the type's chapters`(
        type: StoredType,
        picked: Boolean,
        backedUp: Boolean,
        reads: Boolean,
        checks: Boolean,
        named: String?,
        rereads: Boolean,
    ) {
        preferences.enabled().set(true)
        preferences.pageReader().set(TranslationPreferences.PAGE_READER_AI)
        preferences.pageCheckReadings().set(checks)
        engine = engine("Picked", picked)
        backup = engine("Backup", backedUp)
        pageReader = engine("Reader", reads)
        // A tap agrees to each named engine's own payee, joined in the order the names are
        val byName = mapOf("Picked" to engine, "Backup" to backup, "Reader" to pageReader)
        val payees = { names: String ->
            Payees(names.split(BILLED_TOGETHER).joinToString(BILLED_TOGETHER) { Spending.payee(byName[it]!!) })
        }

        actions().billing(type) shouldBe named?.let { Billing(it, payees(it), rereads) }
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(StoredType::class)
    fun `translating a series shown as its original turns its own switch on, and queues each series' chapters`(
        type: StoredType,
    ) = scope.runTest {
        val picked = listOf(picked(10, 1), picked(20, 2))
        val added = actions().translate(type, picked, members = listOf(1L, 2L), agreed = Payees("Claude"))

        ownSwitch(type, 1) shouldBe true
        queued() shouldBe listOf(
            Queued(EntryId.of(type, 1), 10, 10, Payees("Claude")),
            Queued(EntryId.of(type, 2), 20, 20, Payees("Claude")),
        )
        added shouldBe 2
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(StoredType::class)
    fun `translating again renews the chapter where it is kept, deleting nothing, and queues it`(type: StoredType) =
        scope.runTest {
            val _ = actions().translateAgain(type, listOf(picked(10, 2)), members = listOf(2L), agreed = null)

            cache.renewed.keys shouldBe setOf(RenewedChapter(type, 2, "/c10", "en"))
            folder.deleted shouldBe emptyList()
            queued() shouldBe listOf(Queued(EntryId.of(type, 2), 10, 10, agreed = null))
        }

    @ParameterizedTest(name = "{0}, again {1}")
    @CsvSource("NOVELS, true", "NOVELS, false", "MANGA, true", "MANGA, false")
    fun `a details page's Translate again renews the chapter and queues it, its Translate only queues it`(
        type: StoredType,
        again: Boolean,
    ) = scope.runTest {
        mockIoDispatcher(StandardTestDispatcher(testScheduler))
        try {
            // Its snackbar never closes, so both of its scopes are ones the test does not wait for
            val verbs = ChapterTranslationVerbs.of<PickedChapter>(
                actions(),
                type,
                backgroundScope,
                backgroundScope,
                SnackbarHostState(),
                mockk(relaxed = true),
                clearSelection = {},
                members = { listOf(2L) },
                picked = { it },
                mergeScope = { MergeScope.Source },
            )

            verbs.translate(listOf(picked(10, 2)), again)
            runCurrent()

            cache.renewed.keys shouldBe setOf(RenewedChapter(type, 2, "/c10", "en")).filterTo(HashSet()) { again }
            queued() shouldBe listOf(Queued(EntryId.of(type, 2), 10, 10, agreed = null))
        } finally {
            resetIoDispatcher()
        }
    }

    // What the settings screen's Clear translations calls
    @Test
    fun `clearing every translation ends the taps of the readers and of the queue, whose chapters stay queued`() =
        scope.runTest {
            cache.rows["key"] = "EN"
            val _ = actions().translate(StoredType.NOVELS, listOf(picked(10, 2)), listOf(2L), Payees("Claude"))
            val tapped = storage.taps.now()

            val _ = actions().clear()

            storage.taps.isOverSince(ChapterKey(StoredType.NOVELS, 10), tapped) shouldBe true
            queued() shouldBe listOf(Queued(EntryId.Novel(2), 10, 10, agreed = null))
            cache.rows shouldBe emptyMap()
        }

    // The queue is saved first, or an app killed in between would start with the taps and nothing left to show for them
    @ParameterizedTest(name = "{0} of {1}, the queue saved {2}")
    @CsvSource(
        "Clear, NOVELS, true",
        "Clear, MANGA, true",
        "Clear, NOVELS, false",
        "Clear, MANGA, false",
        "Delete, NOVELS, true",
        "Delete, MANGA, true",
        "Delete, NOVELS, false",
        "Delete, MANGA, false",
    )
    fun `a translation is deleted only once the queue is saved without the taps it ends`(
        verb: String,
        type: StoredType,
        saves: Boolean,
    ) = scope.runTest {
        val _ = actions().translate(type, listOf(picked(10, 2)), listOf(2L), Payees("Claude"))
        runCurrent()
        store.works = saves
        val clearedAt = mutableListOf<List<String?>>()
        folder.onDelete = { clearedAt += store.saved.map { it.asked } }

        val done = if (verb == "Clear") actions().clear() else actions().delete(type, listOf(picked(10, 2)))

        done shouldBe if (saves) Deletion.WHOLE else Deletion.NOT_SAVED
        val savedThen = if (verb == "Clear") listOf(null) else emptyList()
        clearedAt shouldBe listOf(savedThen).filter { saves }
    }

    @ParameterizedTest(name = "{0} of {1}, a file that {2}")
    @CsvSource(
        "Clear, NOVELS, stays",
        "Clear, NOVELS, throws",
        "Delete, NOVELS, stays",
        "Delete, NOVELS, throws",
        "Delete, MANGA, stays",
        "Delete, MANGA, throws",
        "Delete all, NOVELS, throws",
        "Delete all, MANGA, stays",
    )
    fun `a delete short of whole says some translations stay, one that throws included`(
        verb: String,
        type: StoredType,
        file: String,
    ) = scope.runTest {
        folder.stays = file == "stays"
        folder.onDelete = { if (file == "throws") error("disk") }

        val done = when (verb) {
            "Clear" -> actions().clear()
            "Delete" -> actions().delete(type, listOf(picked(10, 2)))
            else -> actions().deleteAll(type, listOf(2L))
        }

        done shouldBe Deletion.PARTLY
    }

    // Retranslate this series follows Translate again: every chapter of the series renewed, nothing deleted or queued
    @ParameterizedTest(name = "{0}")
    @EnumSource(StoredType::class)
    fun `Retranslate renews every chapter of the series at once, deleting and queuing nothing`(type: StoredType) =
        scope.runTest {
            val replans = mutableListOf<Replan>()
            backgroundScope.launch { service.replans.toList(replans) }
            runCurrent()

            actions().retranslate(EntryId.of(type, 2))
            runCurrent()

            // Once for the whole series, so an open reader draws again once
            replans shouldBe listOf(Replan.Ended(setOf(ChapterKey(type, 40), ChapterKey(type, 42))))

            cache.renewed.keys shouldBe
                setOf(RenewedChapter(type, 2, "/c40", "en"), RenewedChapter(type, 2, "/c42", "en"))
            folder.deleted shouldBe emptyList()
            queued() shouldBe emptyList()
        }

    // Series 1's own switch is off, 2's on, and 3 follows its type's default; the master switch is the callers'
    @ParameterizedTest(name = "{0}, series {1}, default on {2}: translates {3}")
    @CsvSource(
        "NOVELS, 1, true, false, true",
        "NOVELS, 2, false, true, true",
        "NOVELS, 3, true, true, ",
        "NOVELS, 3, false, false, true",
        "MANGA, 1, true, false, true",
        "MANGA, 2, false, true, true",
        "MANGA, 3, true, true, ",
        "MANGA, 3, false, false, true",
    )
    fun `a series translates by its own switch, else its default, and Translate turns on one that would not`(
        type: StoredType,
        seriesId: Long,
        defaultOn: Boolean,
        translates: Boolean,
        switchedTo: Boolean?,
    ) = scope.runTest {
        // The other type's default is the opposite, so a subject reading the wrong one fails
        preferences.translateNovels().set(defaultOn == (type == StoredType.NOVELS))
        preferences.translateMangaPages().set(defaultOn == (type == StoredType.MANGA))
        val subject = if (type == StoredType.NOVELS) novels else manga

        subject.translates(seriesId) shouldBe translates
        subject.switchOn(listOf(seriesId))
        // One already translating by its default keeps following it
        ownSwitch(type, seriesId) shouldBe switchedTo
    }

    // Series 1 is shown as its original, series 2 translated, each read as the chapter is saved rather than from what
    // the download held when it was queued
    @ParameterizedTest(name = "{0}, series {1}, on {2}, setting {3}, charges {4}: queued {5}")
    @CsvSource(
        "NOVELS, 1, true, true, false, false",
        "NOVELS, 2, true, true, false, true",
        "NOVELS, 2, true, false, false, false",
        "NOVELS, 2, true, true, true, false",
        "NOVELS, 2, false, true, false, false",
        "MANGA, 1, true, true, false, false",
        "MANGA, 2, true, true, false, true",
        "MANGA, 2, true, false, false, false",
        "MANGA, 2, true, true, true, false",
        "MANGA, 2, false, true, false, false",
    )
    fun `a downloaded chapter is queued only with both switches on, for free, for a series set to translate now`(
        type: StoredType,
        seriesId: Long,
        on: Boolean,
        setting: Boolean,
        charges: Boolean,
        queued: Boolean,
    ) = scope.runTest {
        preferences.enabled().set(on)
        preferences.translateDownloads().set(setting)
        engine = engine("Engine", charges)
        val pretranslate = PretranslateDownloads(preferences, planning(), queue, listOf(novels, manga), scope)

        pretranslate.saved(EntryId.of(type, seriesId), chapterId = 10, sourceOrder = 10)
        advanceUntilIdle()

        queued() shouldBe listOf(Queued(EntryId.of(type, seriesId), 10, 10, agreed = null)).filter { queued }
        // A download finishing is no tap, which alone gives a failed model another try
        retried shouldBe 0
    }

    @Test
    fun `a novel chapter with no engine set up ends its plan before its text is read`() = scope.runTest {
        // Series 3 follows its type's default, so it would be held before its engine is looked at
        preferences.translateNovels().set(true)
        val plan = novels.plan(QueueEntry(1, 3, 10, 10, StoredType.NOVELS))

        plan shouldBe QueuePlan.Skipped(TranslationStatus.Original(TranslationStatus.Reason.NO_ENGINE))
        planned shouldBe emptyList()
    }

    @ParameterizedTest(name = "{0}: {1}")
    @CsvSource(
        "NOVELS, no engine, NO_ENGINE",
        "MANGA, no engine, NO_ENGINE",
        "MANGA, page models away, MODELS_MISSING",
    )
    fun `a queued chapter translated whole is read from what is kept, whatever stops its translation`(
        type: StoredType,
        stopped: String,
        why: TranslationStatus.Reason,
    ) = scope.runTest {
        preferences.translateNovels().set(true)
        preferences.translateMangaPages().set(true)
        folder.whole = setOf(10)
        val read = TranslatedChapter(EntryId.Manga(3), 10, "2", "/m3", "Chapter 10", "/c10")
        val spec = ChapterJobSpec(read, emptyList(), engine("Free", charges = false), "engine", "ja", "en")
        val run = MangaPageTranslator.Plan.Run(read, "ja", "en", "Engine", "", "decision", spec)
        coEvery { pageTranslator.plan(any(), any(), true) } returns run
        if (stopped == "no engine") {
            mangaPlan = MangaPageTranslator.Plan.Skip(TranslationStatus.Original(why))
        } else {
            mangaPlan = run
            every { pageTranslator.modelsReady() } returns false
        }
        val subject = if (type == StoredType.NOVELS) novels else manga

        val plan = subject.plan(QueueEntry(3, 3, 10, 10, type)) as QueuePlan.Run

        (plan.isFinished() to plan.unready) shouldBe (true to TranslationStatus.Original(why))
    }

    // By it the queue serves a chapter no tap covers from what is kept, rather than hold it for a charge
    // Chapter 40 is read as its copy on the device, 41
    @ParameterizedTest(name = "{0}, translated whole {1}, given Translate again {2}: asks {3}")
    @CsvSource(
        "NOVELS, 10|41, false, false",
        "MANGA, 10|41, false, false",
        "NOVELS, 10, false, true",
        "MANGA, 10, false, true",
        "NOVELS, 10|41, true, true",
        "MANGA, 10|41, true, true",
    )
    fun `only chapters not translated whole are asked about before an engine that charges`(
        type: StoredType,
        whole: String,
        again: Boolean,
        asks: Boolean,
    ) = scope.runTest {
        engine = engine("Claude", charges = true)
        folder.whole = whole.split('|').map(String::toLong).toSet()
        if (again) cache.renew(listOf(RenewedChapter(type, 3, "/c41", "en")), 1)

        val billing = actions().billing(type, listOf(picked(10, 3), picked(40, 2)), MergeScope.Group)

        (billing?.engine == "Claude") shouldBe asks
    }

    @ParameterizedTest(name = "{0}, recorded finished {1}")
    @CsvSource("NOVELS, true", "NOVELS, false", "MANGA, true", "MANGA, false")
    fun `a queued chapter's plan says whether it is recorded translated whole`(
        type: StoredType,
        recorded: Boolean,
    ) = scope.runTest {
        preferences.translateNovels().set(true)
        preferences.translateMangaPages().set(true)
        engine = engine("Free", charges = false)
        val read = TranslatedChapter(EntryId.Manga(3), 10, "2", "/m3", "Chapter 10", "/c10")
        val spec = ChapterJobSpec(read, emptyList(), engine!!, "engine", "ja", "en")
        mangaPlan = MangaPageTranslator.Plan.Run(read, "ja", "en", "Engine", "", "decision", spec)
        folder.finished = recorded
        val subject = if (type == StoredType.NOVELS) novels else manga

        val plan = subject.plan(QueueEntry(3, 3, 10, 10, type)) as QueuePlan.Run

        plan.isFinished() shouldBe recorded
    }

    // Turning a type's default off holds its queued chapters, as the master switch does, rather than dropping them
    @ParameterizedTest(name = "{0}, default on {1}: held {2}")
    @CsvSource("NOVELS, false, true", "NOVELS, true, false", "MANGA, false, true", "MANGA, true, false")
    fun `a queued chapter of a series following its type's default is held while that default is off`(
        type: StoredType,
        defaultOn: Boolean,
        held: Boolean,
    ) = scope.runTest {
        preferences.translateNovels().set(defaultOn)
        preferences.translateMangaPages().set(defaultOn)
        engine = engine("Free", charges = false)
        val subject = if (type == StoredType.NOVELS) novels else manga

        val plan = subject.plan(QueueEntry(1, 3, 10, 10, type))

        (plan == QueuePlan.Held(HoldReason.OFF)) shouldBe held
        planned.isEmpty() shouldBe held
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(StoredType::class)
    fun `deleting a translation takes the chapter off the queue too`(type: StoredType) = scope.runTest {
        val _ = actions().translate(type, listOf(picked(10, 2), picked(20, 2)), members = listOf(2L), agreed = null)

        val _ = actions().delete(type, listOf(picked(10, 2)))

        queued().map { it.chapterId } shouldBe listOf(20L)
    }

    /**
     * A merged row is queued as the reader opens it: the copy on the device under another source, so the queue, the
     * run and an open reader name one chapter; a source chip's reader opens the row's own, so it is queued as itself.
     */
    @ParameterizedTest(name = "{0} in {1} scope")
    @MethodSource("scopes")
    fun `a merged row is queued as the copy its reader opens`(type: StoredType, merge: MergeScope, queued: Long) =
        scope.runTest {
            val _ = actions().translate(type, listOf(picked(40, 2)), listOf(2L, 3L), agreed = null, merge)

            val series = if (queued == 41L) 3L else 2L
            queued() shouldBe listOf(Queued(EntryId.of(type, series), queued, 40, agreed = null))
        }

    /**
     * Queued as a merged row: one from before copies were queued, or whose queued copy left the device while another member's stays, is
     * read from the copy on the device, which the reader opens and the translation is kept under.
     */
    @ParameterizedTest(name = "{0}")
    @EnumSource(StoredType::class)
    fun `a queued merged row is read from its copy on the device`(type: StoredType) = scope.runTest {
        engine = engine("Free", charges = false)
        val subject = if (type == StoredType.NOVELS) novels else manga

        val _ = subject.plan(QueueEntry(1, 2, 40, 40, type))

        planned shouldBe listOf(41L)
    }

    /** A tap under a source chip agreed to pay for that source's copy, so no other copy may be bought in its place. */
    @ParameterizedTest(name = "{0}, again {1}, on the device as {2}")
    @CsvSource(
        "NOVELS, false, 41",
        "NOVELS, true, 41",
        "NOVELS, false, ",
        "MANGA, false, 41",
        "MANGA, true, 41",
        "MANGA, false, ",
    )
    fun `a row queued under a source chip is planned as itself`(
        type: StoredType,
        again: Boolean,
        copy: Long?,
    ) = scope.runTest {
        onDevice = setOfNotNull(copy)
        installed = setOf("3")
        engine = engine("Free", charges = false)
        val picked = listOf(picked(40, 2))
        val _ = if (again) {
            actions().translateAgain(type, picked, listOf(2L, 3L), agreed = null, MergeScope.Source)
        } else {
            actions().translate(type, picked, listOf(2L, 3L), agreed = null, MergeScope.Source)
        }

        val _ = (if (type == StoredType.NOVELS) novels else manga).plan(queue.queued.value.single())

        planned shouldBe listOf(40L)
    }

    // Novels only: a manga chapter is translated from the device alone, so no other source's copy is ever bought
    @Test
    fun `a novel row whose source failed to load is queued and planned as itself`() = scope.runTest {
        onDevice = emptySet()
        installed = setOf("3")
        failed = setOf("2")
        engine = engine("Free", charges = false)

        val _ = actions().translate(StoredType.NOVELS, listOf(picked(40, 2)), listOf(2L, 3L), agreed = null)
        val _ = novels.plan(queue.queued.value.single())

        planned shouldBe listOf(40L)
    }

    // Looking a source up waits for every plugin or extension to load, for an answer that could not change
    @ParameterizedTest(name = "{0}, {1}")
    @CsvSource("NOVELS, unmerged", "NOVELS, on the device", "MANGA, unmerged", "MANGA, on the device")
    fun `a row that is read from one place whatever is installed waits for no source`(
        type: StoredType,
        case: String,
    ) = scope.runTest {
        val row = if (case == "unmerged") picked(12, 1) else picked(40, 2)

        val read = (if (type == StoredType.NOVELS) novels else manga).translatedAs(listOf(row))

        (read.map { it.id } to sourcesAsked) shouldBe (listOf(if (case == "unmerged") 12L else 41L) to 0)
    }

    // Left queued while the sources load, it would be translated and paid for as it is being deleted
    @ParameterizedTest(name = "{0}")
    @EnumSource(StoredType::class)
    fun `a deleted chapter is off the queue before its other copies are looked for`(type: StoredType) =
        scope.runTest {
            onDevice = emptySet()
            val _ = actions().translate(type, listOf(picked(40, 2)), listOf(2L, 3L), agreed = null, MergeScope.Source)
            sourcesLoading = CompletableDeferred()

            val deleting = launch { val _ = actions().delete(type, listOf(picked(40, 2))) }
            runCurrent()

            queued() shouldBe emptyList()
            sourcesLoading!!.complete(Unit)
            deleting.join()
        }

    /**
     * With no copy on the device and its own source gone, a row is worked on as the copy a reader opens, the one a
     * download fetches: it could be read from nowhere else, and what is kept is kept under that copy.
     */
    @ParameterizedTest(name = "{0}")
    @EnumSource(StoredType::class)
    fun `a row whose source is gone is queued and planned as the copy a download fetches`(type: StoredType) =
        scope.runTest {
            onDevice = emptySet()
            installed = setOf("3")
            engine = engine("Free", charges = false)
            val subject = if (type == StoredType.NOVELS) novels else manga

            val _ = subject.plan(QueueEntry(1, 2, 40, 40, type))
            val _ = actions().translate(type, listOf(picked(40, 2)), listOf(2L, 3L), agreed = null)

            planned shouldBe listOf(41L)
            queued() shouldBe listOf(Queued(EntryId.of(type, 3), 41, 40, agreed = null))
        }

    @ParameterizedTest(name = "{0}")
    @EnumSource(StoredType::class)
    fun `a row whose source is gone is not paid for where the copy a download fetches is translated whole`(
        type: StoredType,
    ) = scope.runTest {
        onDevice = emptySet()
        installed = setOf("3")
        engine = engine("Claude", charges = true)
        folder.whole = setOf(41)

        actions().billing(type, listOf(picked(40, 2)), MergeScope.Group) shouldBe null
    }

    @ParameterizedTest(name = "{0}, {1}")
    @CsvSource("NOVELS, AGAIN", "NOVELS, DELETE", "MANGA, AGAIN", "MANGA, DELETE")
    internal fun `translating again or deleting a row whose source is gone reaches the copy a download fetches`(
        type: StoredType,
        verb: Verb,
    ) = scope.runTest {
        onDevice = emptySet()
        installed = setOf("3")

        verb.reach(this@TranslationActionsTest, type, MergeScope.Group) shouldBe listOf("/c40", "/c41")
    }

    // Its source gone or not, what is on the device is what a reader opens
    @ParameterizedTest(name = "{0}")
    @EnumSource(StoredType::class)
    fun `a row on the device is planned as itself though its source is gone`(type: StoredType) = scope.runTest {
        onDevice = setOf(40L)
        installed = setOf("3")
        engine = engine("Free", charges = false)
        val subject = if (type == StoredType.NOVELS) novels else manga

        val _ = subject.plan(QueueEntry(1, 2, 40, 40, type))

        planned shouldBe listOf(40L)
    }

    // With no copy on the device a reader opens the one a download fetches, so a run of it is told under that id
    @ParameterizedTest(name = "{0}, copy on the device {1}, the row's own source installed {2}: read from it {3}")
    @CsvSource(
        "NOVELS, true, true, true",
        "NOVELS, false, false, true",
        "NOVELS, false, true, false",
        "MANGA, true, true, true",
        "MANGA, false, false, true",
        "MANGA, false, true, false",
    )
    fun `a row is read from the merged copy its reader opens`(
        type: StoredType,
        copyOnDevice: Boolean,
        ownInstalled: Boolean,
        read: Boolean,
    ) = scope.runTest {
        if (!copyOnDevice) onDevice = emptySet()
        if (!ownInstalled) installed = setOf("3")
        val subject = if (type == StoredType.NOVELS) novels else manga

        subject.readFromCopy(41, seriesId = 3, rows = mapOf(40L to 2L)) shouldBe setOf(40L).filter { read }.toSet()
    }

    /** A verb that reaches what is kept, and the addresses it reached. */
    internal enum class Verb(val reach: suspend TranslationActionsTest.(StoredType, MergeScope) -> List<String>) {
        AGAIN({ type, scope ->
            val _ = actions().translateAgain(type, listOf(picked(40, 2)), listOf(2L, 3L), agreed = null, scope)
            cache.renewed.keys.map { it.url }
        }),
        DELETE({ type, scope ->
            val _ = actions().delete(type, listOf(picked(40, 2)), scope)
            folder.deleted.map { it.chapterUrl }
        }),
    }

    /**
     * What is kept may sit under the row or under its copy, so translating again and deleting reach both; a source
     * chip reaches only its own row, never another source's translation.
     */
    @ParameterizedTest(name = "{0}, {1}, {2} scope")
    @MethodSource("verbs")
    internal fun `translating again or deleting a merged row reaches the copies its scope reaches`(
        type: StoredType,
        verb: Verb,
        merge: MergeScope,
        reaches: List<String>,
    ) = scope.runTest {
        verb.reach(this@TranslationActionsTest, type, merge) shouldBe reaches
    }

    // Whether a running chapter goes on or starts over, over the plan its type makes; its text is not prepared twice
    @ParameterizedTest(name = "{0} leaves it running {1}")
    @CsvSource(
        "another prompt, true",
        "its prompt, false",
        "its prompt on an engine that reads none, true",
        "Translate novels, true",
        "its own switch, false",
        "the chunk size, true",
        "the engine, false",
        "the backup, false",
        "a name it holds, false",
        "a name it does not hold, true",
        "a learned name, true",
    )
    fun `a running novel chapter's plan stands unless a change decides its answers`(
        change: String,
        stands: Boolean,
    ) = scope.runTest {
        engine = engine("Claude", charges = true)
        every { engine!!.takesPrompt } returns (change != "its prompt on an engine that reads none")
        backup = engine("Backup", charges = true)
        novelRows[3] = novelSibling.copy(viewerFlags = NovelTranslation.flagOf(true))
        val plan = novels.plan(QueueEntry(1, 2, 40, 1)) as QueuePlan.Run
        fun editPrompt(id: String) = preferences.prompts().run {
            set(get().map { if (it.id == id) it.copy(text = it.text + " Be terse.") else it })
        }
        suspend fun name(source: String, learned: Boolean = false) =
            GlossaryTerm(source, "Name", learned = learned).let {
                if (learned) {
                    glossary.learn(StoredType.NOVELS, 3, listOf(it))
                } else {
                    glossary.put(StoredType.NOVELS, 3, it)
                }
            }

        when (change) {
            "another prompt" -> editPrompt(TranslationPrompt.FIX)
            "Translate novels" -> preferences.translateNovels().set(!preferences.translateNovels().get())
            "its own switch" -> novelRows[3] = novelSibling.copy(viewerFlags = NovelTranslation.flagOf(false))
            "the chunk size" -> preferences.chunkSize().set(3)
            "the engine" -> engine = engine("Gemini", charges = true)
            "the backup" -> backup = null
            "a name it holds" -> name("가나")
            "a name it does not hold" -> name("다라")
            "a learned name" -> name("가나", learned = true)
            else -> editPrompt(TranslationPrompt.TRANSLATE)
        }

        (plan.keyNow() == plan.key) shouldBe stands
        planned shouldBe listOf(41L)
    }

    // Manga only: a novel chapter is its text, which a source that gives none fails to load
    @Test
    fun `a manga chapter that opens with no pages fails for that rather than counting as translated`() = runTest {
        coEvery { pageTranslator.plan(any(), any()) } returns
            mockk<MangaPageTranslator.Plan.Run> {
                every { roles } returns emptySet()
                every { standingKey } returns "plan"
            }
        every { pageTranslator.modelsReady() } returns true
        val plan = manga.plan(QueueEntry(1, 2, 40, 1, StoredType.MANGA)) as QueuePlan.Run

        plan.run(TranslationCaller(Consent.FREE) { true }) shouldBe
            ChapterOutcome.Failed(TranslationResult.ErrorCode.NO_PAGES)
    }

    // Novels only: manga offers its chapters on the device alone, so has no online half to count
    @Test
    fun `a merged novel series counts its one unified list, not every source's copy`() = scope.runTest {
        val shown = listOf(chapter(10, 1), chapter(11, 1))
        coEvery { groupChapters.groupChapters(1) } returns
            NovelGroupChapters(chapters = shown, pooledChapters = shown + listOf(chapter(20, 2), chapter(21, 2)))

        val split = actions().chapters(StoredType.NOVELS, listOf(1L))

        split.downloaded.map { it.id } shouldBe listOf(10L)
        split.notDownloaded.map { it.id } shouldBe listOf(11L)
    }

    private fun chapter(id: Long, novelId: Long) = NovelChapter(
        id = id, novelId = novelId, url = "/c$id", name = "Chapter $id", read = false, bookmark = false,
        lastTextProgress = 0L, chapterNumber = id.toDouble(), sourceOrder = id,
        dateFetch = Instant.fromEpochMilliseconds(0L), dateUpload = null, page = "", scanlator = null,
    )

    companion object {
        @JvmStatic
        fun scopes() = StoredType.entries.flatMap { type ->
            listOf(Arguments.of(type, MergeScope.Group, 41L), Arguments.of(type, MergeScope.Source, 40L))
        }

        @JvmStatic
        fun verbs() = StoredType.entries.flatMap { type ->
            Verb.entries.flatMap { verb ->
                listOf(
                    Arguments.of(type, verb, MergeScope.Group, listOf("/c40", "/c41")),
                    Arguments.of(type, verb, MergeScope.Source, listOf("/c40")),
                )
            }
        }
    }
}
