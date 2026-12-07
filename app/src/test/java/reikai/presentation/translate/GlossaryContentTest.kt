package reikai.presentation.translate

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import io.kotest.matchers.shouldBe
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import reikai.domain.translate.GlossaryTerm
import reikai.domain.translate.GlossaryUses
import reikai.domain.translate.editName
import reikai.domain.translate.mergeNames
import reikai.domain.translate.mergeProposals
import reikai.presentation.ComposeTestHost

/** The names list's search, edit sheet and merge, over a list that applies what the screen asks for. */
@RunWith(RobolectricTestRunner::class)
class GlossaryContentTest {

    @get:Rule
    val compose = createComposeRule()

    private var saved: NameDraft? = null

    private fun show(extra: List<GlossaryTerm> = emptyList()) {
        compose.setContent {
            ComposeTestHost {
                var terms by remember {
                    mutableStateOf(
                        listOf(
                            GlossaryTerm("김민수", "Kim Minsu", kind = "character", learned = true),
                            GlossaryTerm("서울", "Seoul", kind = "place"),
                            GlossaryTerm("Soul", "Seoul", kind = "place"),
                        ) + extra,
                    )
                }
                var query by remember { mutableStateOf("") }
                GlossaryContent(
                    loaded = true,
                    isEmpty = false,
                    groups = nameGroups(terms, query),
                    query = query,
                    onSearch = { query = it },
                    onSave = { old, draft ->
                        saved = draft
                        val edit = editName(old, draft.target, draft.kind, draft.uses, draft.sources, draft.locked)
                        terms =
                            terms.filter { it.source !in edit.delete && edit.put.none { p -> p.source == it.source } } +
                            edit.put
                    },
                    onDelete = {},
                    onMerge = { into, from ->
                        terms = terms.filter { it.target == into.target } + mergeNames(into, from)
                    },
                    onImport = {},
                    onExport = {},
                    onRetranslate = {},
                    onClose = {},
                    proposals = mergeProposals(terms),
                    onKeepApart = { name ->
                        terms = terms.map { if (it.target == name.target) it.copy(locked = true) else it }
                    },
                )
            }
        }
    }

    @Test
    fun `a search by another spelling shows only that name, with its spellings`() {
        show()

        compose.onNodeWithText("Search any spelling").performTextInput("Soul")

        compose.onAllNodesWithText("Kim Minsu").assertCountEquals(0)
        compose.onNodeWithText("Matches: Soul, 서울").assertExists()
    }

    @Test
    fun `keeping a learned spelling in the edit sheet saves it as the user's own`() {
        show()
        compose.onNodeWithText("Kim Minsu").performClick()

        compose.onNodeWithContentDescription("Keep this spelling").performClick()
        compose.onNodeWithText("Save").performClick()

        compose.onNodeWithText("Matches: 김민수").assertExists()
    }

    @Test
    fun `two names picked by a long press merge into the spelling chosen`() {
        show()
        compose.onNodeWithText("Kim Minsu").performTouchInput { longClick() }
        compose.onNodeWithText("Seoul").performTouchInput { longClick() }

        compose.onNodeWithText("Merge").performClick()
        compose.onNode(hasText("Seoul") and hasAnyAncestor(isDialog())).performClick()

        compose.onAllNodesWithText("Kim Minsu").assertCountEquals(0)
        compose.onNodeWithText("Matches: Soul, 김민수 (learned), 서울").assertDoesNotExist()
        compose.onNodeWithText("Matches: Soul, 김민수, 서울").assertExists()
    }

    @Test
    fun `a search drops the picks, so a merge never takes a name it hides`() {
        show()
        compose.onNodeWithText("Kim Minsu").performTouchInput { longClick() }
        compose.onNodeWithText("Seoul").performTouchInput { longClick() }

        compose.onNodeWithText("Search any spelling").performTextInput("Soul")

        compose.onNodeWithText("Translation").assertExists()
    }

    @Test
    fun `turning a use off in the edit sheet saves the name without it`() {
        show()
        compose.onNodeWithText("Seoul").performClick()

        compose.onNodeWithText("Before translating").performScrollTo().performClick()
        compose.onNodeWithText("Save").performClick()

        saved?.uses shouldBe (GlossaryUses.KEEP or GlossaryUses.SHOWN)
    }

    @Test
    fun `a learned name like one of the user's own merges into it from its proposal`() {
        show(listOf(GlossaryTerm("서을", "Seol", kind = "place", learned = true)))

        compose.onNodeWithText("Seol looks like Seoul").assertExists()
        compose.onNodeWithText("Merge").performClick()

        compose.onNodeWithText("Matches: Soul, 서울, 서을").assertExists()
    }

    @Test
    fun `a learned name kept apart is no longer proposed`() {
        show(listOf(GlossaryTerm("서을", "Seol", kind = "place", learned = true)))

        compose.onNodeWithText("Keep apart").performClick()

        compose.onAllNodesWithText("Seol looks like Seoul").assertCountEquals(0)
    }
}
