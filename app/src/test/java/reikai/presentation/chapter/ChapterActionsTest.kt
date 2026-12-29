package reikai.presentation.chapter

import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import reikai.data.chapter.RecentLink
import reikai.data.chapter.ReleaseRow
import reikai.data.chapter.UnavailableChapter
import reikai.domain.chapter.ReviewItem
import reikai.domain.chapter.VerifiedDownload
import reikai.domain.entry.EntryId
import reikai.domain.library.ContentType
import reikai.domain.library.StoredType
import reikai.presentation.ComposeTestHost

@RunWith(RobolectricTestRunner::class)
class ChapterActionsTest {
    @get:Rule
    val compose = createComposeRule()

    private val row = ReleaseRow(
        id = 7, owner = 1, source = "1", titleUrl = "/book", title = "Book", url = "/old",
        name = "Opening", number = 1.0, groups = emptyList(), since = 900, read = false,
        bookmark = true, progress = 3, key = "release", recovery = 1, confirmed = 900,
        correction = null, marked = null, group = null, visits = 1, sessions = 0,
        decisions = 0, translated = 0, extra = 0, moves = 0, pending = 0,
    )
    private val target = row.copy(
        id = 8, name = "New", url = "/new", since = null, bookmark = false,
        progress = 0, visits = 0, key = null, recovery = null, confirmed = null,
    )
    private val item = ReviewItem(
        StoredType.MANGA,
        row,
        listOf(target),
        deletable = true,
        canRestore = false,
        protected = true,
        hasCopy = true,
        file = VerifiedDownload("root", "chapter.cbz", "proof"),
    )
    private val chapter = UnavailableChapter(1, 7, "Book", "1", "Opening", 900, false, true, 3)
    private val unavailable = UnavailableRow(EntryId.Manga(1), chapter, "Source")
    private val move = RecentLink(StoredType.MANGA, 1, 7, "Book", "Opening", false, 1, "batch")

    private fun actions(
        current: ReviewItem = item,
        onRemove: (ReviewItem, Boolean) -> Unit = { _, _ -> error("Unexpected deletion") },
        onLink: (ReviewItem, ReleaseRow) -> Unit = { _, _ -> error("Unexpected link") },
    ) {
        compose.setContent {
            ComposeTestHost {
                ChapterActions(ReviewDialog.Actions(current, unavailable), {}, onRemove, onLink, {})
            }
        }
    }

    @Test
    fun restoringTheOriginalLinkRequiresConfirmation() {
        var selected: ReleaseRow? = null
        actions(item.copy(canRestore = true), onLink = { _, picked -> selected = picked })
        compose.onNodeWithText("Restore original link").performScrollTo().performClick()
        assertNull(selected)
        compose.onNodeWithText("Check that the link still opens the same chapter", substring = true).assertExists()
        compose.onNodeWithText("Cancel").performClick()
        assertNull(selected)
        compose.onNodeWithText("Restore original link").performScrollTo().performClick()
        compose.onNodeWithText("Restore original link").assertIsEnabled().performClick()
        assertEquals(row, selected)
    }

    @Test
    fun protectedActivityAndDownloadEachNeedExplicitConsent() {
        var removed: Boolean? = null
        actions(onRemove = { _, files -> removed = files })
        compose.onNodeWithText("Remove").performScrollTo().performClick()
        compose.onNodeWithText("The database recovery copy will also be deleted").assertExists()
        compose.onNodeWithText("Remove").assertIsNotEnabled()
        compose.onNodeWithText("Delete saved progress, bookmarks and history").performScrollTo().performClick()
        compose.onNodeWithText("Remove").assertIsNotEnabled()
        compose.onNodeWithText("Delete the downloaded files").performScrollTo().performClick()
        compose.onNodeWithText("Remove").assertIsEnabled()
        compose.onNodeWithText("Cancel").performClick()
        compose.onNodeWithText("Remove").performScrollTo().performClick()
        compose.onNodeWithText("Remove").assertIsNotEnabled()
        compose.onNodeWithText("Delete the downloaded files").performScrollTo().performClick()
        compose.onNodeWithText("Remove").assertIsNotEnabled()
        assertNull(removed)
        compose.onNodeWithText("Delete saved progress, bookmarks and history").performScrollTo().performClick()
        compose.onNodeWithText("Remove").performClick()
        assertEquals(true, removed)
    }

    @Test
    fun ownershipUncertainOffersNoDestructiveAction() {
        actions(item.copy(file = null, deletable = false, candidates = emptyList()))
        compose.onNodeWithText("Remove").assertDoesNotExist()
        compose.onNodeWithText("Read offline").assertDoesNotExist()
        compose.onNodeWithText("Choose replacement").assertDoesNotExist()
    }

    @Test
    fun aDuplicateNameRequiresChoosingAndConfirmingTheSpecificAddress() {
        val second = target.copy(id = 9, url = "https://example.org/alternate?private=value")
        var selected: ReleaseRow? = null
        actions(item.copy(candidates = listOf(target, second)), onLink = { _, picked -> selected = picked })
        compose.onNodeWithText("Choose replacement").performScrollTo().performClick()
        compose.onNodeWithText("private", substring = true).assertDoesNotExist()
        compose.onNodeWithText("/alternate", substring = true).performClick()
        compose.onNodeWithText("/alternate", substring = true).assertExists()
        assertNull(selected)
        compose.onNodeWithText("Link chapters").performClick()
        assertEquals(second, selected)
    }

    @Test
    fun undoAndRetryStayAccessibleAfterTheLastUnavailableChapterReturns() {
        val pending = move.copy(type = StoredType.NOVELS, pending = true)
        val selected = mutableListOf<RecentLink>()
        compose.setContent {
            ComposeTestHost {
                UnavailableChaptersContent(
                    emptyList(),
                    showType = true,
                    navigateUp = {},
                    moves = listOf(pending, move),
                    onMove = { selected.add(it) },
                )
            }
        }
        compose.onNodeWithText("No unavailable chapters").assertDoesNotExist()
        compose.onNodeWithText("Retry").performClick()
        compose.onNodeWithText("Undo").performClick()
        assertEquals(listOf(pending, move), selected)
    }

    @Test
    fun linksRespectMembershipVisibilityAndOverlappingIds() = runTest {
        val group = MutableStateFlow(listOf(1L, 2L))
        val visible = MutableStateFlow(ContentType.ALL)
        val pending = move.copy(owner = 2, pending = true)
        val novel = move.copy(type = StoredType.NOVELS)
        val moves = flowOf(listOf(move, pending, novel))
        val changes = visibleMoves(EntryId.Manga(1), visible, { group }, moves)
            .onEach {
                if (it.size == 2) group.value = listOf(1L) else visible.value = ContentType.NOVELS
            }
            .take(3)
            .toList()
        assertEquals(listOf(listOf(pending, move), listOf(move), emptyList()), changes)
        val global = visibleMoves(null, visible, { error("Global review has no group") }, moves)
        assertEquals(listOf(listOf(novel)), global.take(1).toList())
    }
}
