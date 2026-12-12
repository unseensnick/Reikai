package reikai.presentation.translate

import androidx.compose.foundation.layout.requiredHeight
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.unit.dp
import io.kotest.matchers.shouldBe
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import reikai.presentation.ComposeTestHost
import reikai.translate.page.model.PageModel

/** The licences screen's Models section credits every work a page model it can fetch is made from. */
@RunWith(RobolectricTestRunner::class)
class TranslationCreditsTest {

    @get:Rule
    val compose = createComposeRule()

    @Test
    fun `every model the page pipeline can fetch is credited`() {
        // Tall enough that every row is composed
        compose.setContent {
            ComposeTestHost { LazyColumn(Modifier.requiredHeight(4_000.dp)) { translationCredits(onAbout = {}) } }
        }

        PageModel.entries.map { it.credit.title }.distinct()
            .filter { compose.onAllNodesWithText(it).fetchSemanticsNodes().isEmpty() } shouldBe emptyList()
    }
}
