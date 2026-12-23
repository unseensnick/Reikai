package reikai.presentation.translate

import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isNotSelected
import androidx.compose.ui.test.isSelected
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import io.kotest.matchers.shouldBe
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import reikai.presentation.ComposeTestHost
import reikai.translate.engine.ListedModel

/** The model picker: what it offers from the server's list and what a pick or a typed name sets. */
@RunWith(RobolectricTestRunner::class)
class ModelPickerDialogTest {

    @get:Rule
    val compose = createComposeRule()

    private val picked = mutableListOf<String>()

    private fun showPicker(current: String = "strong") = compose.setContent {
        ComposeTestHost {
            ModelPickerDialog(
                models = listOf(ListedModel("fast", "Fast Model"), ListedModel("strong", "Strong Model")),
                error = null,
                current = current,
                recommended = listOf("retired", "fast"),
                onPick = { picked += it },
                onDismiss = {},
            )
        }
    }

    @Test
    fun `each model reads as a radio button, the one in use selected`() {
        showPicker(current = "fast")

        // Fast Model in view twice, under Recommended and All models, each a radio button in use
        val radio = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton)
        compose.onAllNodes(radio and isSelected() and hasText("Fast Model")).assertCountEquals(2)
        compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Strong Model"))
        compose.onAllNodes(radio and isNotSelected() and hasText("Strong Model")).assertCountEquals(1)
    }

    @Test
    fun `how many models the server listed is shown, whatever the search narrows`() {
        showPicker()
        compose.onNode(hasSetTextAction()).performTextInput("Strong")

        compose.onNodeWithText("All models (2)").assertExists()
    }

    @Test
    fun `a recommended model is offered only while the server lists it`() {
        showPicker()

        // once under Recommended and once under All models
        compose.onAllNodesWithText("Fast Model").assertCountEquals(2)
        compose.onAllNodesWithText("retired", substring = true).assertCountEquals(0)
    }

    @Test
    fun `a listed model picked by its name sets its id`() {
        showPicker(current = "fast")

        compose.onNodeWithText("Search or type a model").performTextInput("Strong")
        compose.onNodeWithText("Strong Model").performClick()

        picked shouldBe listOf("strong")
    }

    @Test
    fun `a name the server does not list can be typed and picked`() {
        showPicker()

        compose.onNodeWithText("Search or type a model").performTextInput("my-model")
        compose.onNodeWithText("Use my-model").performClick()

        picked shouldBe listOf("my-model")
    }

    @Test
    fun `a model the server lists twice shows once rather than crashing the list`() {
        compose.setContent {
            ComposeTestHost {
                ModelPickerDialog(
                    models = listOf(ListedModel("fast", "Fast Model"), ListedModel("fast", "Fast Model")),
                    error = null,
                    current = "",
                    recommended = emptyList(),
                    onPick = {},
                    onDismiss = {},
                )
            }
        }

        compose.onAllNodesWithText("Fast Model").assertCountEquals(1)
    }
}
