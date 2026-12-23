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
import org.robolectric.RobolectricTestRunner
import reikai.presentation.ComposeTestHost
import reikai.translate.TranslationProgress

/**
 * The reader's loading dialog always has a way out: Cancel withdraws a step or a pick, and a load that cannot
 * be withdrawn (a manga reload, which emptied its chapter first) closes the reader instead.
 */
@RunWith(RobolectricTestRunner::class)
class ReaderLoadingDialogTest {

    @get:Rule
    val compose = createComposeRule()

    private val chosen = mutableListOf<String>()

    private fun show(
        canWithdraw: Boolean = true,
        webUrl: String? = null,
        translation: TranslationProgress? = null,
    ) = compose.setContent {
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
    fun `Cancel withdraws a load that can be`() {
        show(canWithdraw = true)

        compose.onNodeWithText("Cancel").performClick()

        chosen shouldBe listOf("cancel")
    }

    @Test
    fun `a load that cannot be withdrawn closes the reader`() {
        show(canWithdraw = false)

        compose.onNodeWithText("Close reader").performClick()

        chosen shouldBe listOf("close")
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
        show(translation = TranslationProgress(20, 81))

        compose.onAllNodesWithText("Translating, 20 of 81 paragraphs").assertCountEquals(1)
    }

    companion object {
        private const val WEB_VIEW = "Open in WebView"
    }
}
