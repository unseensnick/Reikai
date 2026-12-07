package reikai.translate.page

import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import reikai.domain.translate.TranslationPreferences
import reikai.domain.translate.TranslationPrompt
import reikai.domain.translate.TranslationSwitch
import reikai.novel.translate.ChapterJobSpec
import reikai.novel.translate.SeriesTranslationSettings
import reikai.novel.translate.TitleTranslator
import reikai.novel.translate.TranslatedChapter
import reikai.novel.translate.TranslationPlanning
import reikai.novel.translate.TranslationStatus
import reikai.novel.translate.engine.TranslationEngine
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.manga.model.Manga

/** Whether a manga chapter's pages are translated, by the rules a novel chapter is planned by. */
class MangaPageTranslatorTest {

    private val engine = mockk<TranslationEngine>(relaxed = true)

    private fun global(on: Boolean, mangaDefault: Boolean) = TranslationPlanning.Global(
        isOn = on,
        translateNovels = false,
        translateMangaPages = mangaDefault,
        engine = TranslationPlanning.SelectedEngine(engine, "engine"),
        backup = null,
        target = "en",
        prompts = listOf(TranslationPrompt(TranslationPrompt.TRANSLATE, "Translate", "text")),
        promptId = TranslationPrompt.TRANSLATE,
        chunkSize = 20,
        contextUnits = 3,
        sourceLanguage = "auto",
    )

    @ParameterizedTest(name = "on {0}, manga default {1}, own {2}, {3}: {4}")
    @CsvSource(
        nullValues = ["null"],
        value = [
            "false, true, null, ja, skip",
            "true, false, null, ja, skip",
            "true, false, true, ja, ja",
            "true, true, false, ja, skip",
            "true, true, null, ja, ja",
            // A series of no one language is read as Japanese, the only one the phone's reader reads
            "true, true, null, auto, ja",
            "true, true, null, ko, unsupported",
            "true, true, null, en, skip",
        ],
    )
    fun `a manga chapter is translated by its switch and its language, from Japanese only`(
        on: Boolean,
        mangaDefault: Boolean,
        own: Boolean?,
        language: String,
        expected: String,
    ) = runTest {
        val planning = mockk<TranslationPlanning> {
            every { global() } returns global(on, mangaDefault)
            every { target() } returns "en"
            coEvery { spec(any(), any(), any(), any(), any(), any(), any(), any(), any()) } answers {
                ChapterJobSpec(arg(2), emptyList(), engine, "engine", arg(4), arg(5), "1")
            }
        }
        val titles = mockk<TitleTranslator> { coEvery { languageOf(any(), any()) } returns language }
        val settings = mockk<SeriesTranslationSettings> { coEvery { of(any()) } returns null }
        val preferences = TranslationPreferences(InMemoryPreferenceStore())
        val translator =
            MangaPageTranslator(mockk(), planning, settings, titles, mockk(), mockk(), mockk(), preferences, mockk())
        val manga = Manga.create().copy(id = 1, source = 2, title = "T", viewerFlags = TranslationSwitch.flagOf(own))

        val plan = translator.plan(manga, Chapter.create().copy(id = 3, name = "C", url = "/c"))

        val shown = when (plan) {
            is MangaPageTranslator.Plan.Run -> plan.from
            is MangaPageTranslator.Plan.Skip -> if (plan.status == UNSUPPORTED) "unsupported" else "skip"
        }
        shown shouldBe expected
    }

    private companion object {
        val UNSUPPORTED = TranslationStatus.Original(TranslationStatus.Reason.UNSUPPORTED_LANGUAGE)
    }
}
