package reikai.translate

import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import reikai.domain.translate.FakeGlossaryRepository
import reikai.domain.translate.TranslationPreferences
import reikai.presentation.recents.EmittingPreferenceStore
import reikai.translate.TranslationPlanning.PageReaderSetup
import reikai.translate.engine.EngineRole
import reikai.translate.engine.EngineSelection
import reikai.translate.engine.ReadsImages
import reikai.translate.engine.TranslationEngine

/** What reads manga pages, the one answer every place that asks reads. */
class TranslationPlanningTest {

    private val preferences = TranslationPreferences(EmittingPreferenceStore())

    private fun planning(reader: TranslationEngine?, text: TranslationEngine?, checksReady: Boolean = true) =
        TranslationPlanning(
            preferences,
            object : EngineSelection {
                override fun selected() = text

                override fun engine(role: EngineRole) =
                    if (role == EngineRole.IMAGE_READER) reader else super.engine(role)
            },
            FakeGlossaryRepository(),
            mockk { every { checksReady() } returns checksReady },
        )

    private fun imageReader(local: Boolean) =
        mockk<TranslationEngine>(relaxed = true, moreInterfaces = arrayOf(ReadsImages::class)) {
            every { (this@mockk as ReadsImages).runsLocally } returns local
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
}
