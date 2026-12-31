package reikai.presentation.reader

import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import reikai.domain.library.StoredType
import reikai.domain.manga.MergedChapterProvider
import reikai.translate.Billing
import reikai.translate.ChapterKey
import reikai.translate.Payees
import reikai.translate.Replan
import reikai.translate.TranslatedSeries
import reikai.translate.TranslationStatus
import reikai.translate.page.MangaPageTranslator
import reikai.util.resetVirtualDispatchers
import reikai.util.virtualDispatchers

/**
 * A manga reader opened with translation off still follows its chapters, so the replan the switch sends as it comes
 * on reaches them. The novel reader's reach is pinned in NovelReaderTranslationTest, the switch on both providers in
 * ReaderProviderConformanceTest.
 */
class MangaReaderTranslationSwitchTest {

    @BeforeEach
    fun setUp() {
        virtualDispatchers()
    }

    @AfterEach
    fun tearDown() = resetVirtualDispatchers()

    @Test
    fun `turning translation on plans the chapter of a reader opened with it off`() = runTest {
        MangaReaderViewModelHarness.create().use { harness ->
            val manga = harness.manga(1L, source = 100L, title = "Series")
            harness.chapter(11L, manga, 1.0)
            var plan: MangaPageTranslator.Plan = MangaPageTranslator.Plan.Skip(TranslationStatus.Off)
            val translator = mockk<MangaPageTranslator>(relaxed = true) {
                coEvery { plan(any(), any(), any()) } answers { plan }
            }
            val replans = MutableSharedFlow<Replan>()

            val shown = harness.open(
                manga,
                chapterId = 11L,
                pageTranslator = translator,
                translationReplans = replans,
            ) { model, _ ->
                // The harness opens the model without an activity to install the reader.
                coVerify(exactly = 0) { translator.plan(any(), any(), any()) }
                model.rendererInstalled(gpu = false)
                testScheduler.runCurrent()
                coVerify { translator.plan(any(), any(), any()) }

                // The switch on, with no engine picked yet, plans the chapter as that
                plan = MangaPageTranslator.Plan.Skip(TranslationStatus.Original(TranslationStatus.Reason.NO_ENGINE))
                harness.settle(model) { replans.emit(Replan.All) }
                model.pageTranslation.statusOf(11L).first()
            }

            shown shouldBe TranslationStatus.Original(TranslationStatus.Reason.NO_ENGINE)
        }
    }

    // The novel reader's is in NovelReaderTranslationTest
    @Test
    fun `Translate for more chapters counts for every source of the series read, until it is stopped`() = runTest {
        MangaReaderViewModelHarness.create().use { harness ->
            val manga = harness.manga(1L, source = 100L, title = "Series")
            val sibling = harness.manga(2L, source = 200L, title = "Sibling")
            val address = TranslatedSeries.manga(sibling.id, sibling.source, sibling.url).address
            harness.chapter(11L, manga, 1.0)
            val payees = Payees("Claude")
            val translator = mockk<MangaPageTranslator>(relaxed = true) {
                coEvery { plan(any(), any()) } returns MangaPageTranslator.Plan.Skip(TranslationStatus.Off)
                every { payees() } returns payees
            }

            val group = harness.single(manga).let {
                MergedChapterProvider.Group(mapOf(1L to manga, 2L to sibling), it.chapters, it.sourceNameByMangaId)
            }

            val left = harness.open(manga, 11L, group = group, pageTranslator = translator) { model, _ ->
                harness.settle(model) {
                    model.translatePages(TranslateAsk(11L, Billing("Claude", payees), switchedOn = false), more = 5) {}
                }
                val agreed = model.chaptersLeft.first() to
                    harness.translationTaps.left(StoredType.MANGA, address).first()
                harness.settle(model) { model.stopChaptersLeft() }
                agreed to model.chaptersLeft.first()
            }

            left shouldBe ((5 to 5) to 0)
        }
    }

    // The novel reader's is in NovelReaderTranslationTest
    @Test
    fun `Translate switches its series on, and says where its number could not be saved`() = runTest {
        MangaReaderViewModelHarness.create().use { harness ->
            val manga = harness.manga(1L, source = 100L, title = "Series")
            harness.chapter(11L, manga, 1.0)
            val payees = Payees("Claude")
            val translator = mockk<MangaPageTranslator>(relaxed = true) {
                coEvery { plan(any(), any(), any()) } returns MangaPageTranslator.Plan.Skip(TranslationStatus.Off)
                every { payees() } returns payees
            }
            mockkObject(harness.translationTaps)
            every { harness.translationTaps.askAhead(any(), any(), any(), any()) } returns false
            var lost = 0

            val own = harness.open(manga, 11L, pageTranslator = translator) { model, _ ->
                harness.settle(model) {
                    val ask = TranslateAsk(11L, Billing("Claude", payees), switchedOn = true)
                    model.translatePages(ask, more = 5) { lost++ }
                }
                model.ownPageTranslation.first()
            }

            (own to lost) shouldBe (true to 1)
        }
    }

    // The novel reader's is in NovelReaderTranslationTest
    @Test
    fun `Stop leaves the chapter on screen to its end`() = runTest {
        MangaReaderViewModelHarness.create().use { harness ->
            val manga = harness.manga(1L, source = 100L, title = "Series")
            harness.chapter(11L, manga, 1.0)
            val series = TranslatedSeries.manga(manga.id, manga.source, manga.url)
            val payees = Payees("Claude")
            val taps = harness.translationTaps
            val translator = mockk<MangaPageTranslator>(relaxed = true) {
                coEvery { plan(any(), any(), any()) } returns MangaPageTranslator.Plan.Skip(TranslationStatus.Off)
                every { payees() } returns payees
            }

            harness.open(manga, 11L, pageTranslator = translator) { model, _ ->
                taps.askAhead(series.chapter(10L, "Before", "/10"), setOf(series.address), payees, more = 5)
                listOf(11L, 12L).forEach { taps.count(series.chapter(it, "Chapter", "/$it"), payees) shouldBe true }
                harness.settle(model) { model.stopChaptersLeft() }
            }

            listOf(11L, 12L).filter { taps.standing(ChapterKey(StoredType.MANGA, it)) != null } shouldBe listOf(11L)
        }
    }

    // The novel reader's is in NovelReaderTranslationTest
    @Test
    fun `Translate pays for the chapter its ask was opened on, and switching the series on pays nothing`() = runTest {
        MangaReaderViewModelHarness.create().use { harness ->
            val manga = harness.manga(1L, source = 100L, title = "Series")
            harness.chapter(11L, manga, 1.0)
            harness.chapter(12L, manga, 2.0)
            val payees = Payees("Claude")
            val translator = mockk<MangaPageTranslator>(relaxed = true) {
                coEvery { plan(any(), any(), any()) } returns MangaPageTranslator.Plan.Skip(TranslationStatus.Off)
                every { payees() } returns payees
            }
            fun asked() = listOf(11L, 12L).filter {
                harness.translationTaps.standing(ChapterKey(StoredType.MANGA, it)) !=
                    null
            }

            val paid = harness.open(manga, 11L, pageTranslator = translator) { model, _ ->
                harness.settle(model) { model.setPageTranslation(true) }
                val bySwitch = asked()
                // Opened on the next chapter, which is not the one on screen now
                harness.settle(model) {
                    model.translatePages(TranslateAsk(12L, Billing("Claude", payees), switchedOn = true), more = 0) {}
                }
                bySwitch to asked()
            }

            paid shouldBe (emptyList<Long>() to listOf(12L))
        }
    }
}
