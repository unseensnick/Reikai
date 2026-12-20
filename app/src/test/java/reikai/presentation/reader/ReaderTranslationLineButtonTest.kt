package reikai.presentation.reader

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import io.kotest.matchers.shouldBe
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.ParameterizedRobolectricTestRunner.Parameters
import reikai.presentation.ComposeTestHost
import reikai.translate.TranslationStatus
import reikai.translate.TranslationStatus.Reason

/** Each of the reader line's buttons runs its own verb, whatever status shows it. */
@RunWith(ParameterizedRobolectricTestRunner::class)
class ReaderTranslationLineButtonTest(
    @Suppress("unused") private val case: String,
    private val status: TranslationStatus,
    private val ownTranslation: Boolean?,
    private val button: String,
    private val verb: String,
) {

    @get:Rule
    val compose = createComposeRule()

    @Test
    fun `the line's button runs its verb`() {
        val ran = mutableListOf<String>()
        compose.setContent {
            ComposeTestHost {
                ReaderTranslationLine(
                    status = status,
                    ownTranslation = ownTranslation,
                    targetLanguage = "en",
                    onPickLanguage = { ran += "pick" },
                    onShowOriginal = { ran += "show original" },
                    onTranslate = { ran += "translate" },
                    onRetry = { ran += "retry" },
                )
            }
        }

        compose.onNodeWithText(button).performClick()

        ran shouldBe listOf(verb)
    }

    companion object {
        private val translated = TranslationStatus.Translated("Engine", "ja", "en")

        @JvmStatic
        @Parameters(name = "{0}")
        fun cases() = listOf(
            arrayOf("translated", translated, null, "Show original", "show original"),
            arrayOf("polished", TranslationStatus.Polished("Engine"), null, "Show original", "show original"),
            arrayOf("engine failed", original(Reason.ENGINE_FAILED), null, "Retry", "retry"),
            arrayOf("incomplete", original(Reason.INCOMPLETE), null, "Retry", "retry"),
            arrayOf("not asked", original(Reason.NOT_ASKED), null, "Translate", "retry"),
            arrayOf("stopped", original(Reason.STOPPED), null, "Translate", "retry"),
            arrayOf("series set to its original", TranslationStatus.Off, false, "Translate", "translate"),
        )

        private fun original(reason: Reason) = TranslationStatus.Original(reason)
    }
}
