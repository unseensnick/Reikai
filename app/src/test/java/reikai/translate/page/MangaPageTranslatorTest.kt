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
import reikai.domain.library.StoredType
import reikai.domain.translate.EntryTranslationSettings
import reikai.domain.translate.FakeGlossaryRepository
import reikai.domain.translate.GlossaryTerm
import reikai.domain.translate.TranslationPreferences
import reikai.domain.translate.TranslationPrompt
import reikai.domain.translate.TranslationSwitch
import reikai.translate.ChapterJobSpec
import reikai.translate.SeriesTranslationSettings
import reikai.translate.TitleTranslator
import reikai.translate.TranslatedSeries
import reikai.translate.TranslationPlanning
import reikai.translate.TranslationStatus
import reikai.translate.engine.EngineRole
import reikai.translate.engine.ReadsImages
import reikai.translate.engine.TranslationEngine
import reikai.translate.engine.TranslationEngines
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.manga.model.Manga

/** Whether a manga chapter's pages are translated, by the rules a novel chapter is planned by. */
class MangaPageTranslatorTest {

    private val engine = mockk<TranslationEngine>(relaxed = true)

    private fun global(on: Boolean, mangaDefault: Boolean, improve: String, reader: String, bubbles: String) =
        TranslationPlanning.Global(
            isOn = on,
            translateNovels = false,
            engine = TranslationPlanning.SelectedEngine(engine, "engine"),
            backup = null,
            target = "en",
            prompts = listOf(
                TranslationPrompt(TranslationPrompt.TRANSLATE, "Translate", "text"),
                TranslationPrompt(TranslationPrompt.POLISH, "Polish", "polish", rewrite = true),
            ),
            promptId = TranslationPrompt.TRANSLATE,
            chunkSize = 20,
            contextUnits = 3,
            sourceLanguage = "auto",
            improveEnglish = improve,
            manga = TranslationPlanning.MangaGlobal(
                translate = mangaDefault,
                reader = TranslationPreferences.PAGE_READER_PHONE.takeIf { reader == "phone" }
                    ?: TranslationPreferences.PAGE_READER_AI,
                pageReader = when (reader) {
                    "engine" -> vision
                    "local" -> local
                    else -> null
                }?.let { TranslationPlanning.SelectedEngine(it, it.cacheKey) },
                bubbles = bubbles,
            ),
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

    // Only an engine finding the bubbles itself reads any language; one led by the phone's detector reads Japanese
    @ParameterizedTest(name = "{0}, bubbles by {1}, {2}: {3}")
    @CsvSource(
        "engine, auto, ko, ko",
        "engine, phone, ko, unsupported",
        "engine, phone, ja, ja",
        "local, auto, ko, unsupported",
        "local, model, ko, ko",
    )
    fun `who finds the bubbles decides which languages an engine reads`(
        reader: String,
        bubbles: String,
        language: String,
        expected: String,
    ) = runTest {
        val plan = planned(true, true, null, language, reader, bubbles = bubbles)

        val shown = (plan as? MangaPageTranslator.Plan.Run)?.from
            ?: "unsupported".takeIf { plan == MangaPageTranslator.Plan.Skip(UNSUPPORTED) }
        shown shouldBe expected
    }

    // A reader that translates as it reads leaves the text engine only the chapter's name, which a cleaned chapter
    // keeps as written
    @ParameterizedTest(name = "{0}, {1}, improve {2}: {3}")
    @CsvSource(
        "phone, ja, false, TEXT BACKUP",
        "engine, ko, false, IMAGE_READER TEXT BACKUP",
        "engine, en, false, IMAGE_READER",
        "local, ja, false, IMAGE_READER TEXT BACKUP",
        "engine, en, true, IMAGE_READER TEXT BACKUP",
    )
    fun `the engines a chapter's pages may bill are the ones its reader uses`(
        reader: String,
        language: String,
        improve: Boolean,
        roles: String,
    ) = runTest {
        every { engine.takesPrompt } returns true
        val fix = TranslationPrompt.FIX.takeIf { improve }.orEmpty()

        val plan = planned(true, true, true, language, reader, improve = fix) as MangaPageTranslator.Plan.Run

        plan.roles shouldBe roles.split(' ').map(EngineRole::valueOf).toSet()
    }

    @Test
    fun `a series' own rewrite prompt gives way to the translate prompt, as a page is never polished`() = runTest {
        val settings = mockk<EntryTranslationSettings>(relaxed = true) {
            every { promptId } returns TranslationPrompt.POLISH
        }

        val plan = planned(true, true, null, "ja", "phone", settingsOfSeries = settings) as MangaPageTranslator.Plan.Run

        plan.text.prompt shouldBe "text"
    }

    private val glossary = FakeGlossaryRepository()
    private suspend fun planned(
        on: Boolean,
        mangaDefault: Boolean,
        own: Boolean?,
        language: String,
        reader: String,
        improve: String = "",
        bubbles: String = TranslationPreferences.BUBBLES_AUTO,
        settingsOfSeries: EntryTranslationSettings? = null,
    ): MangaPageTranslator.Plan {
        val planning = mockk<TranslationPlanning> {
            every { global() } returns global(on, mangaDefault, improve, reader, bubbles)
            every { target() } returns "en"
            coEvery { spec(any(), any(), any(), any(), any(), any(), any(), any(), any()) } answers {
                val prompt = arg<TranslationPrompt>(7).text
                ChapterJobSpec(arg(2), emptyList(), engine, "engine", arg(4), arg(5), "1", prompt = prompt)
            }
        }
        val titles = mockk<TitleTranslator> { coEvery { languageOf(any(), any()) } returns language }
        val settings =
            mockk<SeriesTranslationSettings> { coEvery { of(any<TranslatedSeries>()) } returns settingsOfSeries }
        val engines = mockk<TranslationEngines> { every { billing(any()) } returns null }
        val translator = MangaPageTranslator(
            mockk(), planning, settings, titles, mockk(), mockk(), engines, mockk(relaxed = true), glossary,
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

    @ParameterizedTest(name = "{0} x {1} is read at 1/{2}")
    @CsvSource(
        "1200, 1800, 1",
        "1600, 2400, 1",
        "3200, 4800, 2",
        "800, 12000, 1",
        "800, 40000, 2",
        "20000, 20000, 16",
    )
    fun `a page is decoded small enough to fit a phone, a long strip kept at its width`(
        width: Int,
        height: Int,
        sample: Int,
    ) {
        MangaPageTranslator.sampleOf(width, height) shouldBe sample
    }

    private companion object {
        val UNSUPPORTED = TranslationStatus.Original(TranslationStatus.Reason.UNSUPPORTED_LANGUAGE)
        val NO_ENGINE = TranslationStatus.Original(TranslationStatus.Reason.NO_ENGINE)
    }
}
