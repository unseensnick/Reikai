package reikai.translate

import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.EnumSource
import reikai.domain.entry.EntryId
import reikai.domain.library.StoredType
import reikai.domain.translate.FakeGlossaryRepository
import reikai.domain.translate.GlossaryTerm
import reikai.domain.translate.TranslationPreferences
import reikai.domain.translate.TranslationPrompt
import reikai.presentation.recents.EmittingPreferenceStore
import reikai.translate.TranslationPlanning.PageReaderSetup
import reikai.translate.engine.CustomHttpEngine
import reikai.translate.engine.EngineSelection
import reikai.translate.engine.Readiness
import reikai.translate.engine.ReadsImages
import reikai.translate.engine.TranslationEngine
import reikai.translate.engine.TranslationEngines
import reikai.util.mockIoDispatcher
import reikai.util.resetIoDispatcher

/** What reads manga pages, the one answer every place that asks reads. */
class TranslationPlanningTest {

    private val preferences = TranslationPreferences(EmittingPreferenceStore()).apply { enabled().set(true) }

    private fun planning(reader: TranslationEngine?, text: TranslationEngine?, checksReady: Boolean = true) =
        TranslationPlanning(
            preferences,
            object : EngineSelection {
                override fun selected() = text

                override fun imageReader() = reader
            },
            FakeGlossaryRepository(),
            mockk { every { checksReady() } returns checksReady },
            FakeSpellings(),
        )

    private fun imageReader(local: Boolean) =
        mockk<TranslationEngine>(relaxed = true, moreInterfaces = arrayOf(ReadsImages::class)) {
            every { (this@mockk as ReadsImages).ledByDefault } returns local
        }

    // An engine reader is led by the phone's detector when the user says so, or, on Automatic, when it runs on
    // their own machine; none answers why, which settings shows
    @ParameterizedTest(name = "{0}, reader {1}, text engine {2}, bubbles by {3}: {4}")
    @CsvSource(
        "same, none, true, auto, reads no images",
        "same, none, false, auto, not set up",
        "ai, none, true, auto, not set up",
        "ai, cloud, true, auto, whole page",
        "ai, cloud, true, phone, led",
        "ai, local, true, auto, led",
        "ai, local, true, model, whole page",
    )
    fun `what reads the pages is the phone's own, an engine led or reading whole pages, or none and why`(
        choice: String,
        reader: String,
        hasText: Boolean,
        bubbles: String,
        expected: String,
    ) {
        preferences.pageReader().set(choice)
        preferences.pageBubbles().set(bubbles)
        val engine = when (reader) {
            "cloud" -> imageReader(local = false)
            "local" -> imageReader(local = true)
            else -> null
        }
        val text = mockk<TranslationEngine>(relaxed = true).takeIf { hasText }

        val answer = planning(engine, text).global().manga.reader

        when (answer) {
            PageReaderSetup.Phone -> "phone"
            is PageReaderSetup.Engine -> if (answer.leads) "led" else "whole page"
            is PageReaderSetup.Unavailable -> when (answer.reason) {
                PageReaderSetup.Reason.NOT_SET_UP -> "not set up"
                PageReaderSetup.Reason.READS_NO_IMAGES -> "reads no images"
            }
        } shouldBe expected
    }

    @Test
    fun `while translation is off the setup names no engine and builds none`() {
        preferences.enabled().set(false)
        preferences.pageReader().set(TranslationPreferences.PAGE_READER_AI)
        var built = 0
        val engines = object : EngineSelection {
            override fun selected(): TranslationEngine? = imageReader(local = false).also { built++ }

            override fun backup(): TranslationEngine? = imageReader(local = false).also { built++ }

            override fun imageReader() = this@TranslationPlanningTest.imageReader(local = false).also { built++ }
        }

        TranslationPlanning(
            preferences,
            engines,
            FakeGlossaryRepository(),
            mockk(relaxed = true),
            FakeSpellings(),
        ).global()

        built shouldBe 0
    }

    // Browsing is never a tap asking to spend, so a picked engine that charges translates no title
    @ParameterizedTest(name = "engine charges {0}: titles translated {1}")
    @CsvSource("false, true", "true, false")
    fun `titles are translated only by a picked engine that charges nothing`(charges: Boolean, translated: Boolean) {
        val engine = mockk<TranslationEngine>(relaxed = true) { every { chargesPerUse } returns charges }
        val global = TranslationPlanning.Global(
            isOn = true,
            translateNovels = true,
            engine = TranslationPlanning.SelectedEngine(engine, "key"),
            backup = null,
            target = "en",
            prompts = emptyList(),
            promptId = "",
            chunkSize = 20,
            contextUnits = 0,
            sourceLanguage = "auto",
            translateTitles = true,
        )

        (global.titles != null) shouldBe translated
    }

    @Test
    fun `a key typed into the picked engine is a change in what charges, though no plan setting changed`() = runTest {
        // The setup is built on IO, here the test's own scheduler
        mockIoDispatcher(StandardTestDispatcher(testScheduler))
        try {
            preferences.engineId().set(CustomHttpEngine.ID)
            preferences.customHttpUrl().set("http://pc/translate")
            val engines = TranslationEngines(
                { mockk(relaxed = true) },
                preferences,
                mockk { every { included } returns false },
                mockk { every { included } returns false },
                mockk(),
                backgroundScope,
            )
            val planning =
                TranslationPlanning(
                    preferences,
                    engines,
                    FakeGlossaryRepository(),
                    mockk(relaxed = true),
                    FakeSpellings(),
                )
            val changed = backgroundScope.async { planning.chargeChanges.first() }
            runCurrent()
            // Collecting is no change, or every listener would plan its chapters again on subscribing
            val onSubscribe = changed.isCompleted

            preferences.customHttpApiKey().set("key")
            runCurrent()

            (onSubscribe to changed.isCompleted) shouldBe (false to true)
        } finally {
            resetIoDispatcher()
        }
    }

    // A manga tap agrees to every engine its type may use, a cleaned page's plan bills only its reader
    @ParameterizedTest(name = "agreed to {0}, billed {1}: covered {2}")
    @CsvSource(
        ", , true",
        ", A, false",
        "A, , true",
        "A, A, true",
        "A, B, false",
        "A + B, A, true",
        "A + B, B + A, true",
        "A, A + B, false",
    )
    fun `a tap covers a bill whose every engine it agreed to`(agreed: String?, billing: String?, covered: Boolean) {
        TranslationPlanning.covers(agreed, billing) shouldBe covered
    }

    @ParameterizedTest(name = "switched on {0}, models here {1}: {2}")
    @CsvSource("false, true, OFF", "true, true, ON", "true, false, WAITING")
    fun `Check page readings runs only once its models are here, and waits for them until then`(
        on: Boolean,
        ready: Boolean,
        expected: PageReaderSetup.Checks,
    ) {
        preferences.pageReader().set(TranslationPreferences.PAGE_READER_AI)
        preferences.pageCheckReadings().set(on)

        val answer = planning(imageReader(local = false), null, checksReady = ready).global().manga.reader

        (answer as PageReaderSetup.Engine).checks shouldBe expected
    }

    // Learned names are in no key, so nothing bought is asked for again as another member learns one
    @ParameterizedTest(name = "{0}")
    @EnumSource(StoredType::class)
    fun `both engines' requests list what a merged series knows in their language, under the keys of a series alone`(
        type: StoredType,
    ) =
        runTest {
            val engines = List(2) {
                mockk<TranslationEngine>(relaxed = true) {
                    every { takesPrompt } returns true
                    coEvery { readiness(any(), any()) } returns Readiness.READY
                }
            }
            val group = FakeSpellings()
            val planning = TranslationPlanning(
                preferences,
                object : EngineSelection {
                    override fun selected() = engines[0]

                    override fun backup() = engines[1]
                },
                FakeGlossaryRepository(),
                mockk(relaxed = true),
                group,
            )
            val chapter = TranslatedSeries(EntryId.of(type, 1), "src", "Series").chapter(3, "Chapter 1", "/c1")
            suspend fun specs(): List<ChapterJobSpec> {
                val global = planning.global()
                val prompt = TranslationPrompt("own", "Own", "text")
                val spec = planning
                    .spec(global, global.engine!!, chapter, emptyList(), "ko", "en", null, prompt, false, null)
                return listOf(spec, spec.backup!!)
            }
            fun listedBy(specs: List<ChapterJobSpec>) = specs.map { it.outgoing(listOf(TEXT)).request.terms }

            val alone = specs()
            group.members = listOf(
                EntryId.of(type, 2) to listOf(
                    GlossaryTerm("레온", "Reón", learned = true, language = "es"),
                    GlossaryTerm("레온", "Reon", learned = true, language = "en"),
                ),
                EntryId.of(type, 1) to emptyList(),
            )
            val merged = specs()

            (listedBy(alone) to listedBy(merged)) shouldBe
                (List(2) { emptyList<Pair<String, String>>() } to List(2) { listOf("레온" to "Reon") })
            merged.map { ChapterTranslator.unitKey(it, TEXT) } shouldBe
                alone.map { ChapterTranslator.unitKey(it, TEXT) }
        }

    private companion object {
        const val TEXT = "나는 레온"
    }
}
