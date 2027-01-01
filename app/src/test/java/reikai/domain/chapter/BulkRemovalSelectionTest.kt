package reikai.domain.chapter

import androidx.compose.ui.test.assertAll
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isOff
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.performClick
import io.kotest.matchers.shouldBe
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import reikai.data.chapter.ReleaseRow
import reikai.domain.library.StoredType
import reikai.presentation.ComposeTestHost
import reikai.presentation.chapter.ReviewBatchDialog

/** Removing unavailable chapters in bulk cannot be undone, so each one is the user's own tick. */
@RunWith(RobolectricTestRunner::class)
class BulkRemovalSelectionTest {

    @get:Rule
    val compose = createComposeRule()

    private val first = ReleaseRow(
        id = 7, owner = 1, source = "1", titleUrl = "/book", title = "Book", url = "/old/7",
        name = "Opening", number = 1.0, groups = emptyList(), since = 900, read = false,
        bookmark = false, progress = 0, key = "release", recovery = 1, confirmed = 900,
        correction = null, marked = null, group = null, visits = 0, sessions = 0,
        decisions = 0, translated = 0, extra = 0, moves = 0, pending = 0,
    )
    private val second = first.copy(id = 8, url = "/old/8", name = "Closing")
    private val applied = mutableListOf<ReviewBatch>()

    private val remove get() = compose.onNode(hasText("Remove inactive chapters") and hasClickAction())

    private fun show() {
        val changes = listOf(ReviewChange(first), ReviewChange(second))
        val batch = ReviewBatch(StoredType.MANGA, ReviewAction.REMOVE, changes, hasCopy = false)
        compose.setContent {
            ComposeTestHost { ReviewBatchDialog(batch, apply = { applied += it }, onDismiss = {}) }
        }
    }

    @Test
    fun `bulk removal starts with nothing ticked and nothing to remove`() {
        show()

        compose.onAllNodes(isToggleable()).assertCountEquals(2).assertAll(isOff())
        remove.assertIsNotEnabled()
    }

    @Test
    fun `bulk removal takes only the ticked chapters`() {
        show()

        compose.onAllNodes(isToggleable())[1].performClick()
        remove.assertIsEnabled().performClick()

        applied.single().changes.map { it.row } shouldBe listOf(second)
    }
}
