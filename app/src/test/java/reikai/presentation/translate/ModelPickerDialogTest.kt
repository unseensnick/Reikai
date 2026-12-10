package reikai.presentation.translate

import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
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

    private fun showPicker() = compose.setContent {
        ComposeTestHost {
            ModelPickerDialog(
                models = listOf(ListedModel("fast", "Fast Model"), ListedModel("strong", "Strong Model")),
                error = null,
                current = "strong",
                recommended = listOf("retired", "fast"),
                onPick = { picked += it },
                onDismiss = {},
            )
        }
    }

    @Test
    fun `a recommended model is offered only while the server lists it`() {
        showPicker()

        // once under Recommended and once under All models
        compose.onAllNodesWithText("Fast Model").assertCountEquals(2)
        compose.onAllNodesWithText("retired", substring = true).assertCountEquals(0)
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
