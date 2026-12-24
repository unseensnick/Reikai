package reikai.presentation.translate

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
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
