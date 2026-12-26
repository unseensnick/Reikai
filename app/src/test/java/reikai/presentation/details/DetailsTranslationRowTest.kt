package reikai.presentation.details

import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import io.kotest.matchers.shouldBe
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import reikai.presentation.ComposeTestHost
import reikai.translate.TranslationStatus
import reikai.translate.TranslationStatus.Reason
import reikai.translate.engine.TranslationResult.ErrorCode

/** Each state of a details page's translation line in words, with its one button and what that does. */
@RunWith(ParameterizedRobolectricTestRunner::class)
class DetailsTranslationRowTest internal constructor(private val case: Case) {

    @get:Rule
    val compose = createComposeRule()

    @Test
    fun `the line says its state and offers one thing to do`() {
        val taps = mutableListOf<DetailsTranslationTap>()
        compose.setContent { ComposeTestHost { DetailsTranslationRow(case.line, { taps += it }) } }

        compose.onNodeWithText(case.says).assertExists()
        compose.onAllNodes(hasClickAction()).assertCountEquals(listOfNotNull(case.button).size)
        case.button?.let { compose.onNodeWithText(it).performClick() }
        taps shouldBe listOfNotNull(case.tap)
    }

    internal data class Case(
        val line: DetailsTranslationLine,
        val says: String,
        val button: String? = null,
        val tap: DetailsTranslationTap? = null,
    )

    companion object {
        private fun failed(reason: Reason, error: ErrorCode? = null) =
            DetailsTranslationLine.Failed(TranslationStatus.Original(reason, error))

        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        internal fun cases() = listOf(
            Case(DetailsTranslationLine.Untranslated("ko"), "In Korean", "Translate", DetailsTranslationTap.TRANSLATE),
            Case(
                DetailsTranslationLine.Untranslated(null),
                "Shown untranslated",
                "Translate",
                DetailsTranslationTap.TRANSLATE,
            ),
            Case(DetailsTranslationLine.Partly, "Partly translated", "Translate", DetailsTranslationTap.TRANSLATE),
            Case(
                DetailsTranslationLine.Waiting,
                "Waiting for the chapter list",
                "Cancel",
                DetailsTranslationTap.CANCEL,
            ),
            Case(DetailsTranslationLine.Translating(0, 0), "Translating this page", "Stop", DetailsTranslationTap.STOP),
            Case(
                DetailsTranslationLine.Translating(40, 286),
                "Translating, 40 of 286 chapter names",
                "Stop",
                DetailsTranslationTap.STOP,
            ),
            Case(
                DetailsTranslationLine.Translated(setOf("Claude", "DeepL")),
                "Translated by Claude + DeepL",
                "Show original",
                DetailsTranslationTap.SHOW_ORIGINAL,
            ),
            Case(
                DetailsTranslationLine.Original,
                "Shown in the original",
                "Show translation",
                DetailsTranslationTap.SHOW_TRANSLATION,
            ),
            Case(failed(Reason.DOWNLOADING), "Downloading the language model"),
            Case(
                failed(Reason.ENGINE_FAILED, ErrorCode.QUOTA_EXCEEDED),
                "Couldn't translate this page: the account is out of credit or quota",
                "Retry",
                DetailsTranslationTap.RETRY,
            ),
        )
    }
}
