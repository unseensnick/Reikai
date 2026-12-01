package reikai.presentation.library

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTouchInput
import eu.kanade.core.preference.asState
import eu.kanade.tachiyomi.ui.library.LibraryItem
import io.kotest.matchers.shouldBe
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.ParameterizedRobolectricTestRunner.Parameters
import reikai.domain.entry.EntryId
import reikai.presentation.ComposeTestHost
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.domain.library.model.LibraryDisplayMode
import tachiyomi.domain.library.model.LibraryManga
import tachiyomi.domain.manga.model.Manga

/**
 * A Manual category's tiles through the real library layout, in each mode's own grid or column: the drag owns
 * the long press, so a release where it started is not a tap that opens the series, and a move reorders.
 */
@RunWith(ParameterizedRobolectricTestRunner::class)
class LibraryItemsLayoutManualOrderTest(private val displayMode: LibraryDisplayMode) {

    @get:Rule
    val compose = createComposeRule()

    private val rows = listOf(row(1, "Alpha"), row(2, "Beta"), row(3, "Gamma"))
    private val opened = mutableListOf<LibraryItem>()
    private var dropped: List<String>? = null

    private fun show() = compose.setContent {
        ComposeTestHost {
            val scope = rememberCoroutineScope()
            LibraryItemsLayout(
                items = rows,
                displayMode = displayMode,
                getColumnsForOrientation = { InMemoryPreferenceStore().getInt("columns", 3).asState(scope) },
                contentPadding = PaddingValues(),
                selection = emptySet(),
                onClick = { opened += it },
                onLongClick = {},
                onClickContinueReading = null,
                searchQuery = null,
                onGlobalSearchClicked = {},
                drag = ManualOrderDrag { order, _ -> dropped = order.map(::titleOf) },
            )
        }
    }

    @Test
    fun `a long press released on a manual tile does not open the series`() {
        show()

        compose.onNodeWithText("Alpha").performTouchInput {
            down(center)
            advanceEventTime(LONG_PRESS_MS)
            up()
        }
        compose.waitForIdle()

        opened shouldBe emptyList()
    }

    @Test
    fun `a long press moved onto another tile reorders the category`() {
        show()
        val step = centerOf("Gamma") - centerOf("Alpha")

        compose.onNodeWithText("Alpha").performTouchInput {
            down(center)
            advanceEventTime(LONG_PRESS_MS)
            repeat(STEPS) { moveBy(Offset(step.x / STEPS, step.y / STEPS)) }
            up()
        }
        compose.waitForIdle()

        dropped shouldBe listOf("Beta", "Gamma", "Alpha")
    }

    private fun titleOf(item: LibraryItem) = item.libraryManga.manga.title

    private fun centerOf(title: String) = compose.onNodeWithText(title).fetchSemanticsNode().boundsInRoot.center

    private fun row(id: Long, title: String) = LibraryItem(
        libraryManga = LibraryManga(
            manga = Manga.create().copy(id = id, title = title),
            categories = emptyList(),
            totalChapters = 0,
            readCount = 0,
            bookmarkCount = 0,
            latestUpload = null,
            chapterFetchedAt = null,
            lastRead = null,
        ),
        downloadCount = 0,
        unreadCount = 0,
        isLocal = false,
        badges = LibraryItem.Badges(downloadCount = 0, unreadCount = 0, isLocal = false, sourceLanguage = ""),
        entryId = EntryId.Manga(id),
    )

    companion object {
        private const val LONG_PRESS_MS = 1_000L
        private const val STEPS = 20

        // One per cell composable the modes draw; cover only has no title to press.
        @JvmStatic
        @Parameters(name = "{0}")
        fun modes() = listOf<Any>(
            LibraryDisplayMode.List,
            LibraryDisplayMode.ComfortableGrid,
            LibraryDisplayMode.CompactGrid,
        ).map { arrayOf(it) }
    }
}
