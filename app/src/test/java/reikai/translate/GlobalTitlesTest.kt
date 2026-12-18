package reikai.translate

import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import reikai.translate.engine.TranslationEngine

/** Titles are translated by the picked engine with Translate titles on, never one that charges: browsing is no tap. */
class GlobalTitlesTest {

    @ParameterizedTest(name = "titles on {0}, engine charges {1}: titles engine {2}")
    @CsvSource("true, false, true", "true, true, false", "false, false, false")
    fun `titles use the picked engine only while switched on and free`(on: Boolean, charges: Boolean, used: Boolean) {
        val engine = mockk<TranslationEngine> { every { chargesPerUse } returns charges }
        val global = TranslationPlanning.Global(
            isOn = true,
            translateNovels = false,
            engine = TranslationPlanning.SelectedEngine(engine, "engine"),
            backup = null,
            target = "en",
            prompts = emptyList(),
            promptId = "",
            chunkSize = 20,
            contextUnits = 3,
            sourceLanguage = "auto",
            translateTitles = on,
        )

        (global.titles != null) shouldBe used
    }
}
