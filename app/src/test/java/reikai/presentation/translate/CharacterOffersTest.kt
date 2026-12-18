package reikai.presentation.translate

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.StateRestorationTester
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
import reikai.domain.translate.glossaryNames
import reikai.presentation.ComposeTestHost

/** The Translation page's review of learned characters: the ticked ones go on the sheet, the rest are turned down. */
@RunWith(RobolectricTestRunner::class)
class CharacterOffersTest {

    @get:Rule
    val compose = createComposeRule()

    private val offered = glossaryNames(
        listOf(
            GlossaryTerm("미라", "Mira", kind = "character", learned = true),
            GlossaryTerm("레아", "Rhea", kind = "character", learned = true),
        ),
    )

    @Test
    fun `Add puts the ticked characters on the sheet and turns the unticked down`() {
        var answer: Pair<List<String>, List<String>>? = null
        compose.setContent {
            ComposeTestHost {
                Offers(offered) { all, add -> answer = all.map { it.target } to add.map { it.target } }
            }
        }

        compose.onNodeWithText("Review").performClick()
        // In the dialog, since the names list shows them too
        compose.onNode(hasText("Rhea") and hasAnyAncestor(isDialog())).performClick()
        compose.onNode(hasText("Add") and hasAnyAncestor(isDialog())).performClick()

        answer shouldBe (listOf("Mira", "Rhea") to listOf("Mira"))
    }

    /** After the process dies the offers are read again, so the restored review waits for them. */
    @Test
    fun `a review restored before its offers are read stays open`() {
        var offers by mutableStateOf<List<GlossaryName>?>(offered)
        val restoration = StateRestorationTester(compose)
        restoration.setContent { ComposeTestHost { Offers(offers) { _, _ -> } } }
        compose.onNodeWithText("Review").performClick()

        compose.runOnIdle { offers = null }
        restoration.emulateSavedInstanceStateRestore()
        compose.runOnIdle { offers = offered }

        compose.onNodeWithText("Add to character sheet").assertExists()
    }

    @Composable
    private fun Offers(
        offers: List<GlossaryName>?,
        onAnswer: (offered: List<GlossaryName>, add: List<GlossaryName>) -> Unit,
    ) = GlossaryContent(
        loaded = true,
        isEmpty = false,
        groups = nameGroups(offered.flatMap { it.spellings }, ""),
        query = "",
        onSearch = {},
        onSave = { _, _ -> },
        onDelete = {},
        onMerge = { _, _ -> },
        onImport = {},
        onExport = {},
        onRetranslate = {},
        onClose = {},
        characterOffers = offers,
        onAnswerCharacterOffers = onAnswer,
    )
}
