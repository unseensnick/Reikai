package reikai.presentation.details

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import reikai.presentation.ComposeTestHost

/** A long list of other titles folds, so it leaves the rest of the page on the first screen. */
@RunWith(RobolectricTestRunner::class)
class EntryAltTitlesTest {

    @get:Rule
    val compose = createComposeRule()

    private fun show(vararg titles: String) = compose.setContent {
        ComposeTestHost {
            EntryInfoBox(
                isTabletUi = false,
                appBarPadding = 0.dp,
                header = loadedDetails().details.header.copy(altTitles = titles.toList()),
                onCoverClick = {},
                onGlobalSearch = {},
                librarySearch = {},
                onBrowseSource = null,
            )
        }
    }

    @Test
    fun `the titles past the second wait behind a tap`() {
        show("One", "Two", "Three", "Four")
        compose.onNodeWithText("Three").assertDoesNotExist()

        compose.onNodeWithText("+2").performClick()

        compose.onNodeWithText("Four").assertIsDisplayed()
    }

    @Test
    fun `two titles show whole, with nothing to open`() {
        show("One", "Two")

        compose.onNodeWithText("Two").assertIsDisplayed()
        compose.onNodeWithText("+", substring = true).assertDoesNotExist()
    }
}
