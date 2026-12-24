package reikai.presentation.character

import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasSetTextAction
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
import reikai.domain.character.CharacterSheet
import reikai.domain.character.FakeCharacterRepository
import reikai.domain.character.SheetCharacter
import reikai.domain.character.SheetRelation
import reikai.domain.entry.EntryId
import reikai.presentation.ComposeTestHost
import reikai.util.AppScopeRule
import reikai.util.testAppScope

/** The sheet's list and editor, one type: both types run this one screen. */
@RunWith(RobolectricTestRunner::class)
class CharacterSheetContentTest {

    @get:Rule
    val compose = createComposeRule()

    @get:Rule
    val appScopes = AppScopeRule()

    private val repository = FakeCharacterRepository(
        CharacterSheet(
            listOf(SheetCharacter(1, "Léon", "The Lion", ""), SheetCharacter(2, "Mira", "", "")),
            listOf(SheetRelation(1, 2, "sister")),
        ),
    )

    private fun show() {
        val model = CharacterSheetModel(EntryId.Novel(1L), repository, testAppScope())
        compose.setContent {
            ComposeTestHost { CharacterSheetContent(model, onClose = {}) }
        }
    }

    @Test
    fun `a search finds a character by another name`() {
        show()
        compose.waitUntil { compose.onAllNodesWithText("Mira").fetchSemanticsNodes().isNotEmpty() }

        compose.onNodeWithText("Search characters").performTextInput("lion")
        compose.waitUntil { compose.onAllNodesWithText("Mira").fetchSemanticsNodes().isEmpty() }

        compose.onAllNodesWithText("Léon").assertCountEquals(1)
    }

    @Test
    fun `a relationship opens the character it names`() {
        show()
        compose.waitUntil { compose.onAllNodesWithText("Léon").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Léon").performClick()

        compose.onNodeWithText("sister: Mira").performClick()

        compose.onNodeWithText("Léon: listed as sister").assertExists()
    }

    @Test
    fun `a name another character has is taken, with a warning`() {
        show()
        compose.waitUntil { compose.onAllNodesWithText("Mira").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithContentDescription("Add character").performClick()

        compose.onAllNodes(hasSetTextAction())[0].performTextInput("mira")

        compose.onNodeWithText("Another character has this name").assertExists()
    }
}
