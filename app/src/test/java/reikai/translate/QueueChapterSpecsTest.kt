package reikai.translate

import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import reikai.domain.library.StoredType
import reikai.domain.novel.NovelChapterRepository
import reikai.domain.translate.FakeGlossaryRepository
import reikai.domain.translate.TranslationPreferences
import reikai.domain.translate.TranslationPrompt
import reikai.presentation.recents.EmittingPreferenceStore
import reikai.translate.engine.TranslationEngine
import reikai.translate.engine.TranslationEngines
import reikai.translate.page.MangaPageTranslator
import reikai.translate.page.MangaQueueSpecs
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.chapter.repository.ChapterRepository
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.repository.MangaRepository

class QueueChapterSpecsTest {

    // A chapter planned past the hold finds no row here, so it is done; one held waits for a setting to change
    @ParameterizedTest(name = "on {0}, engine charges {1}, asked {2}: held {3}")
    @CsvSource(
        "false, false, true, true",
        "true, true, false, true",
        "true, true, true, false",
        "true, false, false, false",
    )
    fun `a queued chapter is held while translation is off, or while the engine charges for one nobody asked for`(
        on: Boolean,
        charges: Boolean,
        asked: Boolean,
        held: Boolean,
    ) = runTest {
        val specs = QueueChapterSpecs(
            mockk<NovelChapterRepository> { coEvery { getById(any()) } returns null },
            mockk(),
            mockk<ChapterTranslationService> {
                every { isOn } returns on
                every { paid } returns charges
            },
            mockk(),
        )

        val plan = specs.planFor(TranslationTask(1, seriesId = 1, chapterId = 10, sourceOrder = 1, asked = asked))

        (plan == QueuePlan.Wait) shouldBe held
    }

    @Test
    fun `with translation off a queued manga chapter is held as a novel one is`() = runTest {
        val planning = mockk<TranslationPlanning> {
            every { global() } returns TranslationPlanning.Global(
                isOn = false,
                translateNovels = false,
                translateMangaPages = true,
                engine = TranslationPlanning.SelectedEngine(mockk<TranslationEngine>(relaxed = true), "engine"),
                backup = null,
                target = "en",
                prompts = listOf(TranslationPrompt(TranslationPrompt.TRANSLATE, "Translate", "text")),
                promptId = TranslationPrompt.TRANSLATE,
                chunkSize = 20,
                contextUnits = 3,
                sourceLanguage = "auto",
            )
            every { target() } returns "en"
        }
        val engines = mockk<TranslationEngines> { every { mangaPagesCharge() } returns false }
        val translator = MangaPageTranslator(
            mockk(), planning, mockk(), mockk(), mockk(), mockk(), mockk(),
            TranslationPreferences(EmittingPreferenceStore()), mockk(), engines, mockk(), mockk(),
            FakeGlossaryRepository(),
        )
        val manga = MangaQueueSpecs(
            mockk(),
            mockk<MangaRepository> {
                coEvery { getMangaById(any()) } returns Manga.create().copy(id = 1, source = 2, title = "T")
            },
            mockk<ChapterRepository> {
                coEvery { getChapterById(any()) } returns
                    Chapter.create().copy(id = 10, mangaId = 1, name = "C", url = "/c")
            },
            mockk(),
            mockk(),
            mockk(),
            translator,
            engines,
        )
        val specs = QueueChapterSpecs(
            mockk<NovelChapterRepository> { coEvery { getById(any()) } returns null },
            mockk(),
            mockk<ChapterTranslationService> {
                every { isOn } returns false
                every { paid } returns false
            },
            manga,
        )

        val novel = specs.planFor(TranslationTask(1, 1, 10, 1, type = StoredType.NOVELS))
        val mangaPlan = specs.planFor(TranslationTask(2, 1, 10, 1, type = StoredType.MANGA))

        (novel to mangaPlan) shouldBe (QueuePlan.Wait to QueuePlan.Wait)
    }
}
