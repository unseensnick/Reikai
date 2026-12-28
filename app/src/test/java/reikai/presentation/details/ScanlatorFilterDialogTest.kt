package reikai.presentation.details

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import eu.kanade.presentation.manga.components.ScanlatorFilterDialog
import io.kotest.matchers.shouldBe
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import reikai.presentation.ComposeTestHost

@RunWith(RobolectricTestRunner::class)
class ScanlatorFilterDialogTest {

    @get:Rule
    val compose = createComposeRule()

    @Test
    fun `an unnamed chapter is selectable separately from a team named Unknown`() {
        var chosen: Set<String>? = null
        compose.setContent {
            ComposeTestHost {
                ScanlatorFilterDialog(
                    availableScanlators = setOf("", "Unknown"),
                    excludedScanlators = emptySet(),
                    onDismissRequest = {},
                    onConfirm = { chosen = it },
                    novel = true,
                )
            }
        }
        compose.onNodeWithText("Exclude translation groups").assertExists()
        compose.onNodeWithText("Chapters with no group listed").performClick()
        compose.onNodeWithText("OK").performClick()
        chosen shouldBe setOf("")
    }
}
