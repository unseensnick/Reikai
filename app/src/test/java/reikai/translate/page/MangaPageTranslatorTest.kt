package reikai.translate.page

import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import reikai.domain.entry.EntryId
import reikai.domain.library.StoredType
import reikai.domain.translate.FakeGlossaryRepository
import reikai.domain.translate.GlossaryTerm
import reikai.domain.translate.TranslationPreferences
import reikai.domain.translate.TranslationPrompt
import reikai.domain.translate.TranslationSwitch
import reikai.novel.translate.ChapterJobSpec
import reikai.novel.translate.ChapterNameTranslation
import reikai.novel.translate.SeriesTranslationSettings
import reikai.novel.translate.TitleTranslator
import reikai.novel.translate.TranslatedChapter
import reikai.novel.translate.TranslationCaller
import reikai.novel.translate.TranslationPlanning
import reikai.novel.translate.TranslationStatus
import reikai.novel.translate.TranslationStorage
import reikai.novel.translate.engine.ReadsImages
import reikai.novel.translate.engine.TranslationEngine
import reikai.novel.translate.engine.TranslationEngines
import reikai.presentation.recents.EmittingPreferenceStore
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.manga.model.Manga

/** Whether a manga chapter's pages are translated, by the rules a novel chapter is planned by. */
class MangaPageTranslatorTest {

    private val engine = mockk<TranslationEngine>(relaxed = true)

    private fun global(on: Boolean, mangaDefault: Boolean, improve: String = "") = TranslationPlanning.Global(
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
        improveEnglish = improve,
    )

    @ParameterizedTest(name = "read by {0}: {1}")
    @CsvSource("engine, auto", "phone, ja")
    fun `a series of no one language is named only when the phone read it`(reader: String, shown: String) = runTest {
        val plan = planned(true, true, null, "auto", reader) as MangaPageTranslator.Plan.Run

        plan.shownFrom shouldBe shown
    }

    @ParameterizedTest(name = "on {0}, manga default {1}, own {2}, {3}, read by {4}: {5}")
    @CsvSource(
        nullValues = ["null"],
        value = [
            "false, true, null, ja, phone, skip",
            "true, false, null, ja, phone, skip",
            "true, false, true, ja, phone, ja",
            "true, true, false, ja, phone, skip",
            "true, true, null, ja, phone, ja",
            // A series of no one language is read as Japanese, the only one the phone's reader reads
            "true, true, null, auto, phone, ja",
            "true, true, null, ko, phone, unsupported",
            "true, true, null, en, phone, skip",
            // An engine that finds the bubbles reads any language; one picked but not set up reads none
            "true, true, null, ko, engine, ko",
            "true, true, null, ja, missing, no engine",
            // A model on the user's own machine is led by the phone's detector, which reads Japanese only
            "true, true, null, ja, local, ja",
            "true, true, null, ko, local, unsupported",
            // A scanlation in the reading language is cleaned only when switched on by hand, by an engine finding
            // the bubbles, which reads the English already there
            "true, true, true, en, engine, en",
            "true, true, null, en, engine, skip",
            "true, true, true, en, phone, skip",
            "true, true, true, en, local, skip",
        ],
    )
    fun `a manga chapter is translated by its switch, its language and what reads its pages`(
        on: Boolean,
        mangaDefault: Boolean,
        own: Boolean?,
        language: String,
        reader: String,
        expected: String,
    ) = runTest {
        val plan = planned(on, mangaDefault, own, language, reader)

        val shown = when (plan) {
            is MangaPageTranslator.Plan.Run -> plan.from
            is MangaPageTranslator.Plan.Skip -> when (plan.status) {
                UNSUPPORTED -> "unsupported"
                NO_ENGINE -> "no engine"
                else -> "skip"
            }
        }
        shown shouldBe expected
    }

    @Test
    fun `what reads the pages is part of what decides them, so one reader's pages are never shown as another's`() =
        runTest {
            val readers = listOf("phone", "engine", "local")

            val decisions = readers.map {
                (
                    planned(on = true, mangaDefault = true, own = null, language = "ja", reader = it) as
                        MangaPageTranslator.Plan.Run
                    ).decision
            }

            decisions.distinct().size shouldBe 3
        }

    @Test
    fun `a cleaned chapter takes the series' names, which stay out of what decides its pages`() = runTest {
        val before = planned(on = true, mangaDefault = true, own = true, language = "en", reader = "engine")
        glossary.put(StoredType.MANGA, 1, GlossaryTerm("Reon", "Leon"))

        val after = planned(on = true, mangaDefault = true, own = true, language = "en", reader = "engine")

        (after as MangaPageTranslator.Plan.Run).names shouldBe listOf(GlossaryTerm("Reon", "Leon"))
        after.decision shouldBe (before as MangaPageTranslator.Plan.Run).decision
    }

    @Test
    fun `an improved cleaned chapter is rewritten by the text engine, which decides its pages again`() = runTest {
        every { engine.takesPrompt } returns true
        val off = planned(on = true, mangaDefault = true, own = true, language = "en", reader = "engine")

        val on = planned(true, true, true, "en", "engine", improve = TranslationPrompt.FIX)

        (on as MangaPageTranslator.Plan.Run).rewrite?.id shouldBe TranslationPrompt.FIX
        (off as MangaPageTranslator.Plan.Run).rewrite shouldBe null
        on.decision shouldNotBe off.decision
    }

    @ParameterizedTest(name = "{0}, may pay {1}, asked {2}, charges {3}: recorded {4}, name may pay {5}")
    @CsvSource(
        "RAW, true, false, false, true, true",
        "RAW, true, false, true, true, false",
        "RAW, true, true, true, true, true",
        "RAW, false, true, false, true, false",
        "OVERLAID, true, true, false, false, false",
    )
    fun `a chapter kept whole is recorded, its name paid for only when asked or nothing charges, a cleaned one not`(
        mode: PageMode,
        canTranslate: Boolean,
        asked: Boolean,
        charges: Boolean,
        recorded: Boolean,
        nameMayPay: Boolean,
    ) = runTest {
        val names = mutableListOf<String?>()
        val mayPay = mutableListOf<Boolean>()
        val chapterNames = mockk<ChapterNameTranslation> {
            coEvery { translate(any(), any(), any(), any(), any()) } answers {
                mayPay += arg<Boolean>(3)
                "Name"
            }
        }
        val session = mockk<TranslationStorage.Session> {
            coEvery { finish(any(), any(), any()) } answers { names += thirdArg<String?>() }
        }
        val engines = mockk<TranslationEngines> { every { mangaPagesCharge() } returns charges }
        val translator = MangaPageTranslator(
            mockk(), mockk(), mockk(), mockk(), mockk(), mockk(), mockk(), mockk(), mockk(), engines, mockk(),
            chapterNames, glossary,
        )
        val run = MangaPageTranslator.Plan.Run(
            TranslatedChapter(EntryId.Manga(1), 3, "2", "T", "C", "/c"),
            "ja",
            "en",
            "Engine",
            "",
            "decision",
            mode = mode,
        )

        translator.finished(run, session, TranslationCaller(canTranslate) { true }, asked)

        names shouldBe listOfNotNull("Name".takeIf { recorded })
        mayPay shouldBe listOfNotNull(nameMayPay.takeIf { recorded })
    }

    private val glossary = FakeGlossaryRepository()
    private suspend fun planned(
        on: Boolean,
        mangaDefault: Boolean,
        own: Boolean?,
        language: String,
        reader: String,
        improve: String = "",
    ): MangaPageTranslator.Plan {
        val planning = mockk<TranslationPlanning> {
            every { global() } returns global(on, mangaDefault, improve)
            every { target() } returns "en"
            coEvery { spec(any(), any(), any(), any(), any(), any(), any(), any(), any()) } answers {
                ChapterJobSpec(arg(2), emptyList(), engine, "engine", arg(4), arg(5), "1")
            }
        }
        val titles = mockk<TitleTranslator> { coEvery { languageOf(any(), any()) } returns language }
        val settings = mockk<SeriesTranslationSettings> { coEvery { of(any()) } returns null }
        val preferences = TranslationPreferences(EmittingPreferenceStore())
        if (reader != "phone") preferences.pageReader().set(TranslationPreferences.PAGE_READER_AI)
        val engines = mockk<TranslationEngines> {
            every { mangaPagesCharge() } returns false
            every { pageReader() } returns when (reader) {
                "engine" -> vision
                "local" -> local
                else -> null
            }
        }
        val translator = MangaPageTranslator(
            mockk(), planning, settings, titles, mockk(), mockk(), mockk(), preferences, mockk(), engines, mockk(),
            mockk(), glossary,
        )
        val manga = Manga.create().copy(id = 1, source = 2, title = "T", viewerFlags = TranslationSwitch.flagOf(own))
        return translator.plan(manga, Chapter.create().copy(id = 3, name = "C", url = "/c"))
    }

    private val vision = mockk<TranslationEngine>(relaxed = true, moreInterfaces = arrayOf(ReadsImages::class)) {
        every { cacheKey } returns "2:http://pc:1234/v1:qwen3-vl-8b"
    }

    private val local = mockk<TranslationEngine>(relaxed = true, moreInterfaces = arrayOf(ReadsImages::class)) {
        every { cacheKey } returns "2:http://127.0.0.1:1234/v1:qwen3-vl-8b"
        every { (this@mockk as ReadsImages).runsLocally } returns true
    }

    private companion object {
        val UNSUPPORTED = TranslationStatus.Original(TranslationStatus.Reason.UNSUPPORTED_LANGUAGE)
        val NO_ENGINE = TranslationStatus.Original(TranslationStatus.Reason.NO_ENGINE)
    }
}
