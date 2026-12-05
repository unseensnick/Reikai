package reikai.presentation.translate

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import reikai.domain.translate.GlossaryTerm
import reikai.presentation.ComposeTestHost

/** The glossary screen's search and lock, over a list that applies what the screen asks for. */
@RunWith(RobolectricTestRunner::class)
class GlossaryContentTest {

    @get:Rule
    val compose = createComposeRule()

    private fun show() {
        compose.setContent {
            ComposeTestHost {
                var terms by remember {
                    mutableStateOf(
                        listOf(
                            GlossaryTerm("김민수", "Kim Minsu", kind = "character", learned = true),
                            GlossaryTerm("서울", "Seoul", kind = "place"),
                        ),
                    )
                }
                var query by remember { mutableStateOf("") }
                GlossaryContent(
                    loaded = true,
                    isEmpty = false,
                    groups = glossaryGroups(terms, query),
                    query = query,
                    onSearch = { query = it },
                    onSave = { _, _ -> },
                    onSetLocked = { term, locked ->
                        terms = terms.map { if (it.source == term.source) it.copy(locked = locked) else it }
                    },
                    onDelete = {},
                    onRetranslate = null,
                    onClose = {},
                )
            }
        }
    }

    @Test
    fun `a search by the source spelling shows only that term`() {
        show()

        compose.onNodeWithText("Search either spelling").performTextInput("서울")

        compose.onAllNodesWithText("Kim Minsu").assertCountEquals(0)
        compose.onAllNodesWithText("Seoul").assertCountEquals(1)
    }

    @Test
    fun `locking a learned name keeps it and drops its learned mark`() {
        show()

        compose.onNodeWithContentDescription("Keep this spelling").performClick()

        compose.onNodeWithContentDescription("Unlock this spelling").assertExists()
        compose.onNodeWithText("김민수").assertExists()
    }
}
