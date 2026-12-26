package reikai.presentation.translate

import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import io.kotest.matchers.shouldBe
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import reikai.presentation.ComposeTestHost
import reikai.translate.Billing
import reikai.translate.Payees

/** The ask before a details page is translated on an engine that charges: what each tick costs, and what a yes covers. */
@RunWith(RobolectricTestRunner::class)
class TranslatePageDialogTest {

    @get:Rule
    val compose = createComposeRule()

    private val answers = mutableListOf<Pair<Boolean, Boolean>>()

    private fun ask(textRequests: Int, names: Int, nameRequests: Int) = compose.setContent {
        ComposeTestHost {
            TranslatePageDialog(
                billing = Billing("Claude", Payees("Claude")),
                textRequests = textRequests,
                names = names,
                nameRequests = nameRequests,
                onConfirm = { texts, chapterNames -> answers += texts to chapterNames },
                onDismissRequest = {},
            )
        }
    }

    @Test
    fun `unticking the names leaves the page's texts and their own cost`() {
        ask(textRequests = 1, names = 286, nameRequests = 6)
        compose.onNodeWithText("About 7 requests").assertExists()

        compose.onNodeWithText("286 chapter names").performClick()

        compose.onNodeWithText("About 1 request").assertExists()
        compose.onNodeWithText("Translate").performClick()
        answers shouldBe listOf(true to false)
    }

    @Test
    fun `with nothing ticked there is nothing to say yes to`() {
        ask(textRequests = 1, names = 0, nameRequests = 0)
        compose.onNodeWithText("Translate").assertIsEnabled()

        compose.onNodeWithText("Title, description and tags").performClick()

        compose.onNodeWithText("Translate").assertIsNotEnabled()
    }

    @Test
    fun `names alone left to translate offer no tick for the rest`() {
        ask(textRequests = 0, names = 3, nameRequests = 1)

        compose.onNodeWithText("Title, description and tags").assertDoesNotExist()
        compose.onNodeWithText("Translate").performClick()
        answers shouldBe listOf(false to true)
    }
}
