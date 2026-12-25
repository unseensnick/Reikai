package reikai.presentation.translate

import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import reikai.presentation.ComposeTestHost
import reikai.translate.Billing
import reikai.translate.Deletion
import reikai.translate.Payees

/** The ask before a paid translation: a caller undoes on a no what it did for the ask, so a yes must not say no first. */
@RunWith(RobolectricTestRunner::class)
class TranslateAskDialogTest {

    @get:Rule
    val compose = createComposeRule()

    private val answers = mutableListOf<String>()

    private fun ask() = compose.setContent {
        ComposeTestHost {
            TranslateAskDialog(
                count = 1,
                billing = Billing("Claude", Payees("Claude")),
                again = false,
                onConfirm = { answers += "yes" },
                onDismissRequest = { answers += "no" },
            )
        }
    }

    @Test
    fun `Translate answers yes alone`() {
        ask()

        compose.onNodeWithText("Translate").performClick()

        answers shouldBe listOf("yes")
    }

    @Test
    fun `Cancel answers no`() {
        ask()

        compose.onNodeWithText("Cancel").performClick()

        answers shouldBe listOf("no")
    }

    // Every chapter chosen is counted, finished ones included, which most often cost nothing
    @Test
    fun `an export asks about exporting, and says text with a saved translation costs nothing`() {
        compose.setContent {
            ComposeTestHost {
                ExportAskDialog(2, Billing("Claude", Payees("Claude")), { answers += "yes" }, { answers += "no" })
            }
        }

        compose.onNodeWithText("Export 2 translated chapters?").assertExists()
        compose.onNodeWithText("Claude charges only for text with no saved translation").assertExists()
        compose.onNodeWithText("Export").performClick()
        answers shouldBe listOf("yes")
    }

    private fun verbsAsked(again: Boolean) {
        val scope = CoroutineScope(Dispatchers.Unconfined)
        val verbs = ChapterTranslationVerbs<Long>(
            scope,
            scope,
            SnackbarHostState(),
            ApplicationProvider.getApplicationContext(),
            clearSelection = {},
            billing = { _, _ -> Billing("Claude", Payees("Claude")) },
            askAbove = { 0 },
            queue = { chapters, _, _ -> chapters.size },
            forget = { Deletion.WHOLE },
        )
        verbs.translate(listOf(7L, 8L), again)
        compose.setContent { ComposeTestHost { ChapterTranslationDialogs(verbs) } }
        compose.onNodeWithText("Translate 2 chapters?").assertExists()
    }

    @Test
    fun `Translate says text with a saved translation costs nothing`() {
        verbsAsked(again = false)

        compose.onNodeWithText("Claude charges only for text with no saved translation").assertExists()
    }

    @Test
    fun `Translate again says every chapter is charged for`() {
        verbsAsked(again = true)

        compose.onNodeWithText("Claude charges for every chapter it translates").assertExists()
    }

    // An engine that charges translates nothing on an open, so the delete says what doing it again costs
    @Test
    fun `a delete on an engine that charges says so, and on a free one that opening translates again`() {
        var billing by mutableStateOf<Billing?>(Billing("Claude", Payees("Claude")))
        compose.setContent {
            ComposeTestHost { DeleteTranslationsDialog(count = 2, billing, onConfirm = {}, onDismissRequest = {}) }
        }

        compose.onNodeWithText("Claude will charge to translate them again").assertExists()
        billing = null
        compose.onNodeWithText("Each is translated again when you open it").assertExists()
    }
}
