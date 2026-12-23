package reikai.presentation.reader

import android.content.Context
import android.content.ContextWrapper
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import mihon.app.di.AppGraph
import mihon.core.metro.GraphProvider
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
    private val verbs: List<String>,
) {

    @get:Rule
    val compose = createComposeRule()

    @Test
    fun `the line's button runs its verb`() {
        val ran = mutableListOf<String>()
        val context = Graphed(ApplicationProvider.getApplicationContext()) { ran += "forget the failed download" }
        compose.setContent {
            CompositionLocalProvider(LocalContext provides context) {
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
        }

        compose.onNodeWithText(button).performClick()

        ran shouldBe verbs
    }

    /** The app's graph, holding only the engines a failed language model's Retry reads. */
    private class Graphed(base: Context, onRetryModels: () -> Unit) : ContextWrapper(base), GraphProvider<AppGraph> {
        override val graph: AppGraph = mockk {
            every { translationEngines } returns mockk { every { retryModels() } answers { onRetryModels() } }
        }

        override fun getApplicationContext(): Context = this
    }

    companion object {
        private val translated = TranslationStatus.Translated("Engine", "ja", "en")

        @JvmStatic
        @Parameters(name = "{0}")
        fun cases() = listOf(
            arrayOf("translated", translated, null, "Show original", listOf("show original")),
            arrayOf("polished", TranslationStatus.Polished("Engine"), null, "Show original", listOf("show original")),
            arrayOf("engine failed", original(Reason.ENGINE_FAILED), null, "Retry", listOf("retry")),
            arrayOf("incomplete", original(Reason.INCOMPLETE), null, "Retry", listOf("retry")),
            // Asked for again without this, the model stays failed and is never fetched
            arrayOf(
                "language model failed",
                original(Reason.LANGUAGE_MODEL_FAILED),
                null,
                "Retry",
                listOf("forget the failed download", "retry"),
            ),
            arrayOf("not asked", original(Reason.NOT_ASKED), null, "Translate", listOf("retry")),
            arrayOf("stopped", original(Reason.STOPPED), null, "Translate", listOf("retry")),
            arrayOf("series set to its original", TranslationStatus.Off, false, "Translate", listOf("translate")),
        )

        private fun original(reason: Reason) = TranslationStatus.Original(reason)
    }
}
