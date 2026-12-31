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

    private fun show(
        available: Set<String>,
        excluded: Set<String> = emptySet(),
        onConfirm: (Set<String>) -> Unit = {
        },
    ) =
        compose.setContent {
            ComposeTestHost {
                ScanlatorFilterDialog(available, excluded, onDismissRequest = {}, onConfirm = onConfirm)
            }
        }

    @Test
    fun `a series in several languages can hide one, beside its groups`() {
        var chosen: Set<String>? = null
        show(setOf("Team", "lang:fr", "lang:es-419")) { chosen = it }

        compose.onNodeWithText("Français").performClick()
        compose.onNodeWithText("OK").performClick()

        chosen shouldBe setOf("lang:fr")
    }

    @Test
    fun `one language alone is no choice, unless it is hidden already`() {
        show(setOf("Team", "lang:fr"))
        compose.onNodeWithText("Français").assertDoesNotExist()
    }

    @Test
    fun `a hidden language can be shown again`() {
        var chosen: Set<String>? = null
        show(setOf("Team", "lang:fr"), setOf("lang:fr")) { chosen = it }

        compose.onNodeWithText("Français").performClick()
        compose.onNodeWithText("OK").performClick()

        chosen shouldBe emptySet()
    }
}
