package reikai.presentation.translate

import androidx.compose.runtime.Composable
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import reikai.domain.translate.GlossaryTerm
import reikai.domain.translate.TranslationPrompt
import reikai.presentation.ComposeTestHost

/** A rotation recreates the Activity, so each translation dialog left open comes back with what was entered in it. */
@RunWith(ParameterizedRobolectricTestRunner::class)
class TranslateDialogRestoreTest(private val case: Case) {

    @get:Rule
    val compose = createComposeRule()

    @Test
    fun `an open dialog and its draft survive the screen being recreated`() {
        val restoration = StateRestorationTester(compose)
        restoration.setContent { ComposeTestHost { case.content() } }
        case.open(compose)

        restoration.emulateSavedInstanceStateRestore()

        case.check(compose)
    }

    enum class Case(
        val content: @Composable () -> Unit,
        val open: (ComposeContentTestRule) -> Unit,
        val check: (ComposeContentTestRule) -> Unit,
    ) {
        PROMPT_EDIT(
            { PromptListContent(TranslationPrompt.BUILT_IN, onSave = {}, onDelete = {}, onClose = {}) },
            {
                it.onNodeWithText("Translate").performClick()
                it.onNodeWithText("Name").performTextReplacement("Typed")
            },
            { it.onNodeWithText("Typed").assertExists() },
        ),

        // A learned spelling kept and a spelling added, both held outside the dialog's text fields
        NAME_EDIT(
            { Names() },
            {
                it.onNodeWithText("Kim Minsu").performClick()
                it.onNodeWithContentDescription("Keep this spelling").performClick()
                it.onNodeWithText("Add a spelling").performTextInput("민수")
                it.onNodeWithContentDescription("Add a spelling").performClick()
            },
            {
                it.onNodeWithText("민수").assertExists()
                it.onNodeWithContentDescription("Unlock this spelling").assertExists()
            },
        ),

        MERGE(
            { Names() },
            {
                it.onNodeWithText("Kim Minsu").performTouchInput { longClick() }
                it.onNodeWithText("Seoul").performTouchInput { longClick() }
                it.onNodeWithText("Merge").performClick()
            },
            { it.onNodeWithText("Keep which spelling?").assertExists() },
        ),
    }

    companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun cases(): List<Array<Any>> = Case.entries.map { arrayOf<Any>(it) }
    }
}

@Composable
private fun Names() = GlossaryContent(
    loaded = true,
    isEmpty = false,
    groups = nameGroups(
        listOf(
            GlossaryTerm("김민수", "Kim Minsu", kind = "character", learned = true),
            GlossaryTerm("서울", "Seoul", kind = "place"),
        ),
        "",
    ),
    query = "",
    onSearch = {},
    onSave = { _, _ -> },
    onDelete = {},
    onMerge = { _, _ -> },
    onImport = {},
    onExport = {},
    onRetranslate = {},
    onClose = {},
)
