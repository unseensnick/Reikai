package reikai.presentation.recents

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import eu.kanade.presentation.history.components.HistoryDeleteAllDialog
import io.kotest.matchers.shouldBe
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import reikai.domain.library.ContentType
import reikai.presentation.ComposeTestHost

@RunWith(RobolectricTestRunner::class)
class HistoryClearDialogTest {

    @get:Rule
    val compose = createComposeRule()

    @Test
    fun `confirming a single format clears only the format named in the warning`() {
        val requests = mutableListOf<ContentType>()
        val hasCopy = mutableStateOf(false)
        compose.setContent {
            ComposeTestHost {
                HistoryDeleteAllDialog(
                    chip = ContentType.NOVELS,
                    hasRecoveryCopy = hasCopy.value,
                    onDismissRequest = {},
                    onDelete = { requests += it },
                )
            }
        }

        compose.onNodeWithText("Delete all history for Novels?").assertExists()
        val warning = compose.onNodeWithText("The database recovery copy will also be deleted")
        warning.assertDoesNotExist()
        compose.runOnIdle { hasCopy.value = true }
        warning.assertExists()
        compose.onNodeWithText("OK").performClick()

        requests shouldBe listOf(ContentType.NOVELS)
    }
}
