package reikai.presentation.reader

import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import io.kotest.matchers.shouldBe
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import reikai.novel.translate.TranslationProgress
import reikai.presentation.ComposeTestHost

/**
 * The reader's loading dialog always has a way out: Cancel withdraws a step or a pick, and a load that cannot
 * be withdrawn (a manga reload, which emptied its chapter first) closes the reader instead.
 */
@RunWith(ParameterizedRobolectricTestRunner::class)
class ReaderLoadingDialogTest(private val canWithdraw: Boolean, private val label: String, private val left: String) {

    @get:Rule
    val compose = createComposeRule()

    private val chosen = mutableListOf<String>()

    private fun show(webUrl: String?, translation: TranslationProgress? = null) = compose.setContent {
        ComposeTestHost {
            ReaderLoadingDialog(
                dialog = ReaderDialog.Loading(5L, canWithdraw, webUrl),
                translation = translation,
                onOpenInWebView = { url, chapterId -> chosen += "web $url $chapterId" },
                onCancel = { chosen += "cancel" },
                onCloseReader = { chosen += "close" },
            )
        }
    }

    @Test
    fun `the way out does what it names`() {
        show(webUrl = null)

        compose.onNodeWithText(label).performClick()

        chosen shouldBe listOf(left)
    }

    @Test
    fun `Open in WebView opens the loading chapter's page`() {
        show(webUrl = "https://site.example/5")

        compose.onNodeWithText(WEB_VIEW).performClick()

        chosen shouldBe listOf("web https://site.example/5 5")
    }

    @Test
    fun `Open in WebView waits for the page to be known`() {
        show(webUrl = null)

        compose.onAllNodesWithText(WEB_VIEW).assertCountEquals(0)
    }

    @Test
    fun `a chapter being translated says how far it has got`() {
        show(webUrl = null, translation = TranslationProgress(20, 81))

        compose.onAllNodesWithText("Translating, 20 of 81 paragraphs").assertCountEquals(1)
    }

    companion object {
        private const val WEB_VIEW = "Open in WebView"

        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "canWithdraw={0}")
        fun cases() = listOf(
            arrayOf<Any>(true, "Cancel", "cancel"),
            arrayOf<Any>(false, "Close reader", "close"),
        )
    }
}
