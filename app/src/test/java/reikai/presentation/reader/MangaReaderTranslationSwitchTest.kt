package reikai.presentation.reader

import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import reikai.translate.Replan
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
                coEvery { plan(any(), any()) } answers { plan }
            }
            val replans = MutableSharedFlow<Replan>()

            val shown = harness.open(
                manga,
                chapterId = 11L,
                pageTranslator = translator,
                translationReplans = replans,
            ) { model, _ ->
                // The switch on, with no engine picked yet, plans the chapter as that
                plan = MangaPageTranslator.Plan.Skip(TranslationStatus.Original(TranslationStatus.Reason.NO_ENGINE))
                harness.settle(model) { replans.emit(Replan.All) }
                model.pageTranslation.statusOf(11L).first()
            }

            shown shouldBe TranslationStatus.Original(TranslationStatus.Reason.NO_ENGINE)
        }
    }
}
