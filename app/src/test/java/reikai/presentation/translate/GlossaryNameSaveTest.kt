package reikai.presentation.translate

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import io.kotest.matchers.shouldBe
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import reikai.domain.translate.GlossaryName
import reikai.domain.translate.GlossaryTerm
import reikai.domain.translate.editName
import reikai.presentation.ComposeTestHost

/** A name's dialog saves over only the spellings it showed, so one a translation learned meanwhile is kept. */
@RunWith(RobolectricTestRunner::class)
class GlossaryNameSaveTest {

    @get:Rule
    val compose = createComposeRule()

    @Test
    fun `a spelling learned while a name's dialog is open is not deleted by its save`() {
        val terms = mutableStateOf(listOf(GlossaryTerm("김민수", "Kim Minsu", kind = "character")))
        var saved: Pair<GlossaryName?, NameDraft>? = null
        compose.setContent {
            ComposeTestHost {
                GlossaryContent(
                    loaded = true,
                    isEmpty = false,
                    groups = nameGroups(terms.value, ""),
                    query = "",
                    onSearch = {},
                    onSave = { old, draft -> saved = old to draft },
                    onDelete = {},
                    onMerge = { _, _ -> },
                    onImport = {},
                    onExport = {},
                    onRetranslate = {},
                    onClose = {},
                )
            }
        }
        compose.onNodeWithText("Kim Minsu").performClick()
        // Drawn before the spelling is learned, as a dialog the user opened is
        compose.waitForIdle()

        terms.value += GlossaryTerm("민수", "Kim Minsu", kind = "character", learned = true)
        compose.waitForIdle()
        compose.onNodeWithText("Save").performClick()

        val (old, draft) = saved!!
        editName(old, draft.target, draft.kind, draft.uses, draft.sources, draft.locked).delete shouldBe emptyList()
    }
}
