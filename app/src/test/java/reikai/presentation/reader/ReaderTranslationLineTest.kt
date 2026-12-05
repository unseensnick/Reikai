package reikai.presentation.reader

import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import io.kotest.matchers.shouldBe
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import reikai.novel.translate.TranslationStatus
import reikai.presentation.ComposeTestHost

/** The reader's translation line, where a chapter the engine cannot translate offers another target language. */
@RunWith(RobolectricTestRunner::class)
class ReaderTranslationLineTest {

    @get:Rule
    val compose = createComposeRule()

    @Test
    fun `a language the engine cannot translate into is changed from the line`() {
        val picked = mutableListOf<String>()
        compose.setContent {
            ComposeTestHost {
                ReaderTranslationLine(
                    status = TranslationStatus.Original(TranslationStatus.Reason.UNSUPPORTED_LANGUAGE),
                    ownTranslation = null,
                    targetLanguage = "kl",
                    onPickLanguage = { picked += it },
                    onShowOriginal = {},
                    onTranslate = {},
                    onRetry = {},
                )
            }
        }

        compose.onNodeWithText("Change language").performClick()
        compose.onNode(hasScrollAction()).performScrollToNode(hasText("German"))
        compose.onNodeWithText("German").performClick()

        picked shouldBe listOf("de")
    }
}
