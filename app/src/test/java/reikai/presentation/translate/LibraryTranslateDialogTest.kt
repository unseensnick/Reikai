package reikai.presentation.translate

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

/** The library's Translate: downloaded chapters unless the box is ticked, with a warning that names what it costs. */
@RunWith(RobolectricTestRunner::class)
class LibraryTranslateDialogTest {

    @get:Rule
    val compose = createComposeRule()

    @Test
    fun `ticking Include chapters not downloaded counts them, warns of the bill and confirms all`() {
        val confirmed = mutableListOf<Boolean>()
        compose.setContent {
            ComposeTestHost {
                LibraryTranslateDialog(
                    downloaded = 3,
                    more = 40,
                    billing = Billing("Claude", Payees("Claude")),
                    onConfirm = { confirmed += it },
                    onDismissRequest = {},
                )
            }
        }

        compose.onNodeWithText("Include chapters not downloaded (40 more)").performClick()
        compose.onNodeWithText("Translate 43 chapters?").assertExists()
        compose.onNodeWithText(
            "These chapters are fetched from the source, and Claude charges for all text with no saved translation, " +
                "so a whole series can cost a lot",
        ).assertExists()
        compose.onNodeWithText("Translate").performClick()

        confirmed shouldBe listOf(true)
    }

    @Test
    fun `a manga page reader that charges with Check page readings on says rereads cost a request each`() {
        compose.setContent {
            ComposeTestHost {
                LibraryTranslateDialog(
                    downloaded = 3,
                    more = 0,
                    billing = Billing("Claude", Payees("Claude"), rereads = true),
                    onConfirm = {},
                    onDismissRequest = {},
                )
            }
        }

        compose.onNodeWithText(
            "Check page readings may read some speech bubbles again, one more paid request each",
        ).assertExists()
    }

    @Test
    fun `left unticked, Translate counts and confirms only the downloaded chapters`() {
        val confirmed = mutableListOf<Boolean>()
        compose.setContent {
            ComposeTestHost {
                LibraryTranslateDialog(
                    downloaded = 3,
                    more = 40,
                    billing = null,
                    onConfirm = { confirmed += it },
                    onDismissRequest = {},
                )
            }
        }

        compose.onNodeWithText("Translate 3 chapters?").assertExists()
        compose.onNodeWithText("Translate").performClick()

        confirmed shouldBe listOf(false)
    }

    @Test
    fun `with nothing downloaded and the box unticked there is nothing to translate`() {
        compose.setContent {
            ComposeTestHost {
                LibraryTranslateDialog(
                    downloaded = 0,
                    more = 40,
                    billing = null,
                    onConfirm = {},
                    onDismissRequest = {},
                )
            }
        }

        compose.onNodeWithText("Translate").assertIsNotEnabled()
    }
}
