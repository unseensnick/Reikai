package reikai.translate

import eu.kanade.domain.manga.interactor.SetMangaViewerFlags
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.MethodSource
import reikai.domain.entry.EntryId
import reikai.domain.library.StoredType
import reikai.domain.manga.MergedChapterProvider
import reikai.domain.merge.ChapterUnit
import reikai.domain.merge.MergeScope
import reikai.domain.novel.NovelTranslation
import reikai.domain.novel.interactor.GetNextNovelChapter
import reikai.domain.novel.interactor.NovelGroupChapters
import reikai.domain.novel.interactor.SetNovelViewerFlags
import reikai.domain.novel.model.Novel
import reikai.domain.novel.model.NovelChapter
import reikai.domain.translate.FakeGlossaryRepository
import reikai.domain.translate.TranslationPreferences
import reikai.domain.translate.TranslationSwitch
import reikai.presentation.recents.EmittingPreferenceStore
import reikai.translate.TranslationPlanning.Companion.BILLED_TOGETHER
import reikai.translate.engine.EngineRole
import reikai.translate.engine.EngineSelection
import reikai.translate.engine.ReadsImages
import reikai.translate.engine.Spending
import reikai.translate.engine.TranslationEngine
import reikai.translate.engine.TranslationResult
import reikai.translate.page.DeviceChapterRuns
import reikai.translate.page.MangaPageTranslator
import reikai.translate.page.MangaQueueSubject
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.manga.model.Manga
import kotlin.time.Instant

/** What the details page's and the library's translation actions do with the chapters a user picked, either type. */
class TranslationActionsTest {

    private val queue = mockk<TranslationQueue>(relaxed = true)
    private val service = mockk<ChapterTranslationService>(relaxed = true) {
        every { translates(any()) } answers { NovelTranslation.ofFlags(firstArg()) == true }
        every { hasEngine } answers { engine != null }
    }
    private val prepared = mockk<PreparedChapters>(relaxed = true)
    private val setFlags = mockk<SetNovelViewerFlags>(relaxed = true)
    private val setMangaFlags = mockk<SetMangaViewerFlags>(relaxed = true)
    private var engine: TranslationEngine? = null
    private var backup: TranslationEngine? = null
    private var pageReader: TranslationEngine? = null
    private val preferences = TranslationPreferences(EmittingPreferenceStore())
    private val groupChapters = mockk<GetNextNovelChapter> {
        // Series 2 merged with series 3, as the manga below
        coEvery { groupChapters(any()) } answers {
            if (firstArg<Long>() in setOf(2L, 3L)) {
                val pooled = listOf(chapter(40, 2), chapter(41, 3))
                NovelGroupChapters(pooled.take(1), listOf(ChapterUnit(40, 0, 0), ChapterUnit(41, 0, 1)), pooled)
            } else {
                NovelGroupChapters(emptyList())
            }
        }
    }

    // Series 1 shown as its original, series 2 translated, of both types
    private val novelOff = Novel.create().copy(id = 1, viewerFlags = NovelTranslation.flagOf(false), url = "/n1")
    private val novelOn = Novel.create().copy(id = 2, viewerFlags = NovelTranslation.flagOf(true), url = "/n2")
    private val novelSibling = Novel.create().copy(id = 3, url = "/n3")
    private val mangaOff = Manga.create().copy(id = 1, viewerFlags = TranslationSwitch.flagOf(false), url = "/m1")
    private val mangaOn = Manga.create().copy(id = 2, viewerFlags = TranslationSwitch.flagOf(true), url = "/m2")

    // Series 2 merged with series 3, whose copy of chapter 40 (41) is the one on the device
    private val sibling = Manga.create().copy(id = 3, url = "/m3")
    private val mergedRow = Chapter.create().copy(id = 40, mangaId = 2, url = "/c40", name = "Chapter 40")
    private val copyOnDevice =
        Chapter.create().copy(id = 41, mangaId = 3, url = "/c41", name = "Chapter 41", sourceOrder = 41)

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
        novels = mockk {
            coEvery { getByIds(any()) } answers
                { listOf(novelOff, novelOn, novelSibling).filter { it.id in firstArg<List<Long>>() } }
            coEvery { getById(2) } returns novelOn
            coEvery { getById(3) } returns novelSibling
        },
        setFlags = setFlags,
        downloads = mockk {
            // Only chapter 10, and the merged row 40's copy 41, are on the device
            every { downloadedChapterIds(any<Novel>(), any()) } answers
                { secondArg<List<NovelChapter>>().map { it.id }.filter { it == 10L || it == 41L }.toSet() }
        },
        groupChapters = groupChapters,
        preferences = preferences,
        mergeManager = mockk(),
    )

    private val pageTranslator = mockk<MangaPageTranslator> {
        coEvery { plan(any(), any()) } returns MangaPageTranslator.Plan.Skip(TranslationStatus.Off)
    }

    private val manga = MangaQueueSubject(
        mangas = mockk {
            coEvery { getMangaByIds(any()) } answers
                { listOf(mangaOff, mangaOn, sibling).filter { it.id in firstArg<List<Long>>() } }
            coEvery { getMangaById(2) } returns mangaOn
            coEvery { getMangaById(3) } returns sibling
        },
        chapters = mockk {
            coEvery { getChapterById(10) } returns copyOnDevice.copy(id = 10)
            coEvery { getChapterById(40) } returns mergedRow
            coEvery { getChapterById(41) } returns copyOnDevice
            coEvery { getChaptersByMangaIds(listOf(2L)) } returns
                mapOf(2L to listOf(mergedRow, mergedRow.copy(id = 42, url = "/c42")))
        },
        downloadManager = mockk {
            every { getDownloadedChapterIds(any(), any()) } answers
                { firstArg<List<Chapter>>().map { it.id }.filterTo(HashSet()) { it == copyOnDevice.id } }
        },
        deviceRuns = mockk {
            coEvery { run(any(), any(), any(), any()) } returns DeviceChapterRuns.Ran(emptyList(), 0)
        },
        translator = pageTranslator,
        preferences = preferences,
        setFlags = setMangaFlags,
        mergedChapters = mockk {
            coEvery { load(any()) } answers {
                MergedChapterProvider.Group(
                    mangaById = listOf(mangaOn, sibling).associateBy { it.id },
                    chapters = listOf(mergedRow),
                    sourceNameByMangaId = emptyMap(),
                    stitch = listOf(ChapterUnit(40, unit = 0, copyOrder = 0), ChapterUnit(41, unit = 0, copyOrder = 1)),
                    pooledChapters = listOf(mergedRow, copyOnDevice),
                )
            }
        },
        mergeManager = mockk(),
    )

    private val engines = object : EngineSelection {
        override fun selected() = engine

        override fun backup() = backup

        override fun engine(role: EngineRole) = if (role == EngineRole.IMAGE_READER) pageReader else super.engine(role)
    }

    private fun planning() = TranslationPlanning(preferences, engines, FakeGlossaryRepository(), mockk(relaxed = true))

    private fun actions() = TranslationActions(queue, service, planning(), preferences, listOf(novels, manga))

    private fun picked(id: Long, seriesId: Long) = PickedChapter(id, seriesId, id, "Chapter $id", "/c$id")

    private fun engine(name: String, charges: Boolean) =
        mockk<TranslationEngine>(relaxed = true, moreInterfaces = arrayOf(ReadsImages::class)) {
            every { chargesPerUse } returns charges
            every { this@mockk.name } returns name
            every { cacheKey } returns name
        }

    private suspend fun switchedOn(type: StoredType, id: Long, times: Int = 1) = when (type) {
        StoredType.NOVELS -> coVerify(exactly = times) { setFlags.awaitSetTranslation(id, true) }
        else -> coVerify(exactly = times) { setMangaFlags.awaitSetTranslation(id, true) }
    }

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
    ) = runTest {
        val picked = listOf(picked(10, 1), picked(20, 2))
        val _ = actions().translate(type, picked, members = listOf(1L, 2L), agreed = Payees("Claude"))

        switchedOn(type, 1)
        coVerify { queue.enqueue(EntryId.of(type, 1), listOf(10L to 10L), tap = true, agreed = Payees("Claude")) }
        coVerify { queue.enqueue(EntryId.of(type, 2), listOf(20L to 20L), tap = true, agreed = Payees("Claude")) }
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(StoredType::class)
    fun `translating again renews the chapter where it is kept, deleting nothing, and queues it`(type: StoredType) =
        runTest {
            val _ = actions().translateAgain(type, listOf(picked(10, 2)), members = listOf(2L), agreed = null)

            coVerify {
                service.renew(match { it.single().key == ChapterKey(type, 10) && it.single().chapterUrl == "/c10" })
            }
            coVerify(exactly = 0) { service.forgetTranslated(any()) }
            coVerify { queue.enqueue(EntryId.of(type, 2), listOf(10L to 10L), tap = true, agreed = null) }
        }

    // Retranslate this series follows Translate again: every chapter of the series renewed in one call, so under one
    // mark, and nothing deleted or queued
    @ParameterizedTest(name = "{0}")
    @EnumSource(StoredType::class)
    fun `Retranslate renews every chapter of the series under one mark, deleting nothing`(type: StoredType) = runTest {
        actions().retranslate(EntryId.of(type, 2))

        coVerify(exactly = 1) {
            service.renew(
                match { renewed ->
                    renewed.map { it.key } ==
                        listOf(ChapterKey(type, 40), ChapterKey(type, 42))
                },
            )
        }
        coVerify(exactly = 0) { service.forgetTranslated(any()) }
        coVerify(exactly = 0) { queue.enqueue(any(), any(), any(), any()) }
    }

    // Series 1's own switch is off, 2's on, and 3 follows its type's default; the master switch is the callers'
    @ParameterizedTest(name = "{0}, series {1}, default on {2}: translates {3}")
    @CsvSource(
        "NOVELS, 1, true, false",
        "NOVELS, 2, false, true",
        "NOVELS, 3, true, true",
        "NOVELS, 3, false, false",
        "MANGA, 1, true, false",
        "MANGA, 2, false, true",
        "MANGA, 3, true, true",
        "MANGA, 3, false, false",
    )
    fun `a series translates by its own switch, else its default, and Translate turns on one that would not`(
        type: StoredType,
        seriesId: Long,
        defaultOn: Boolean,
        translates: Boolean,
    ) = runTest {
        // The other type's default is the opposite, so a subject reading the wrong one fails
        preferences.translateNovels().set(defaultOn == (type == StoredType.NOVELS))
        preferences.translateMangaPages().set(defaultOn == (type == StoredType.MANGA))
        val subject = if (type == StoredType.NOVELS) novels else manga

        subject.translates(seriesId) shouldBe translates
        subject.switchOn(listOf(seriesId))
        switchedOn(type, seriesId, times = if (translates) 0 else 1)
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
    ) = runTest {
        preferences.enabled().set(on)
        preferences.translateDownloads().set(setting)
        engine = engine("Engine", charges)
        val pretranslate = PretranslateDownloads(preferences, planning(), queue, listOf(novels, manga), this)

        pretranslate.saved(EntryId.of(type, seriesId), chapterId = 10, sourceOrder = 10)
        advanceUntilIdle()

        coVerify(exactly = if (queued) 1 else 0) { queue.enqueue(EntryId.of(type, seriesId), listOf(10L to 10L)) }
    }

    @Test
    fun `a novel chapter with no engine set up ends its plan before its text is read`() = runTest {
        // Series 3 follows its type's default, so it would be held before its engine is looked at
        preferences.translateNovels().set(true)
        val plan = novels.plan(QueueEntry(1, 3, 10, 10, StoredType.NOVELS))

        plan shouldBe QueuePlan.Skipped(TranslationStatus.Original(TranslationStatus.Reason.NO_ENGINE))
        coVerify(exactly = 0) { prepared.of(any()) }
    }

    // Turning a type's default off holds its queued chapters, as the master switch does, rather than dropping them
    @ParameterizedTest(name = "{0}, default on {1}: held {2}")
    @CsvSource("NOVELS, false, true", "NOVELS, true, false", "MANGA, false, true", "MANGA, true, false")
    fun `a queued chapter of a series following its type's default is held while that default is off`(
        type: StoredType,
        defaultOn: Boolean,
        held: Boolean,
    ) = runTest {
        preferences.translateNovels().set(defaultOn)
        preferences.translateMangaPages().set(defaultOn)
        coEvery { service.plan(any(), any(), any()) } returns
            ChapterTranslationService.Planned.Skip(TranslationStatus.Off)
        engine = engine("Free", charges = false)
        val subject = if (type == StoredType.NOVELS) novels else manga

        val plan = subject.plan(QueueEntry(1, 3, 10, 10, type))

        plan shouldBe if (held) QueuePlan.Held(HoldReason.OFF) else QueuePlan.Skipped(TranslationStatus.Off)
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(StoredType::class)
    fun `deleting a translation takes the chapter off the queue too`(type: StoredType) = runTest {
        val _ = actions().delete(type, listOf(picked(10, 2)))

        coVerify { queue.dequeue(listOf(ChapterKey(type, 10L))) }
    }

    /**
     * A merged row is queued as the reader opens it: the copy on the device under another source, so the queue, the
     * run and an open reader name one chapter; a source chip's reader opens the row's own, so it is queued as itself.
     */
    @ParameterizedTest(name = "{0} in {1} scope")
    @MethodSource("scopes")
    fun `a merged row is queued as the copy its reader opens`(type: StoredType, scope: MergeScope, queued: Long) =
        runTest {
            val _ = actions().translate(type, listOf(picked(40, 2)), listOf(2L, 3L), agreed = null, scope)

            val series = if (queued == 41L) 3L else 2L
            coVerify { queue.enqueue(EntryId.of(type, series), listOf(queued to 40L), tap = true, agreed = null) }
        }

    // How each type's plan shows the chapter it reads: the page translator's plan, or the text it prepares
    internal enum class CopyCase(val planned: suspend TranslationActionsTest.() -> Unit) {
        MANGA({
            val _ = manga.plan(QueueEntry(1, 2, 40, 40, StoredType.MANGA))
            coVerify { pageTranslator.plan(any(), match { it.id == copyOnDevice.id }) }
        }),
        NOVELS({
            engine = mockk(relaxed = true)
            val _ = runCatching { novels.plan(QueueEntry(1, 2, 40, 40, StoredType.NOVELS)) }
            coVerify { prepared.of(match<NovelChapter> { it.id == 41L }) }
        }),
    }

    /**
     * A row queued before copies were queued, or whose queued copy left the device while another member's stays, is
     * read from the copy on the device, which the reader opens and the translation is kept under.
     */
    @ParameterizedTest(name = "{0}")
    @EnumSource(CopyCase::class)
    internal fun `a queued merged row is read from its copy on the device`(case: CopyCase) = runTest {
        case.planned(this@TranslationActionsTest)
    }

    /**
     * What is kept may sit under the row or under its copy, so translating again and deleting reach both; a source
     * chip reaches only its own row, never another source's translation.
     */
    @ParameterizedTest(name = "{0}, again {1}, {2} scope")
    @MethodSource("verbs")
    fun `translating again or deleting a merged row reaches the copies its scope reaches`(
        type: StoredType,
        again: Boolean,
        scope: MergeScope,
        reaches: List<Long>,
    ) = runTest {
        val reached = slot<List<TranslatedChapter>>()
        coEvery { service.renew(capture(reached)) } returns Unit
        coEvery { service.forgetTranslated(capture(reached)) } returns true

        val picked = listOf(picked(40, 2))
        val _ = if (again) {
            actions().translateAgain(type, picked, listOf(2L, 3L), agreed = null, scope)
        } else {
            actions().delete(type, picked, scope)
        }

        reached.captured.map { it.key.chapterId } shouldBe reaches
    }

    // Manga only: a novel chapter is its text, which a source that gives none fails to load
    @Test
    fun `a manga chapter that opens with no pages fails for that rather than counting as translated`() = runTest {
        coEvery { pageTranslator.plan(any(), any()) } returns
            mockk<MangaPageTranslator.Plan.Run> { every { roles } returns emptySet() }
        every { pageTranslator.modelsReady() } returns true
        val plan = manga.plan(QueueEntry(1, 2, 40, 1, StoredType.MANGA)) as QueuePlan.Run

        plan.run(TranslationCaller(Consent.FREE) { true }) shouldBe
            ChapterOutcome.Failed(TranslationResult.ErrorCode.NO_PAGES)
    }

    // Novels only: manga offers its chapters on the device alone, so has no online half to count
    @Test
    fun `a merged novel series counts its one unified list, not every source's copy`() = runTest {
        val shown = listOf(chapter(10, 1), chapter(11, 1))
        coEvery { groupChapters.groupChapters(1) } returns
            NovelGroupChapters(chapters = shown, pooledChapters = shown + listOf(chapter(20, 2), chapter(21, 2)))

        val split = actions().chapters(StoredType.NOVELS, listOf(1L))

        (split.downloaded.map { it.id } to split.notDownloaded.map { it.id }) shouldBe (listOf(10L) to listOf(11L))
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
            listOf(true, false).flatMap { again ->
                listOf(
                    Arguments.of(type, again, MergeScope.Group, listOf(40L, 41L)),
                    Arguments.of(type, again, MergeScope.Source, listOf(40L)),
                )
            }
        }
    }
}
