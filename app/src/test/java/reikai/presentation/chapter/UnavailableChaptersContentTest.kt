package reikai.presentation.chapter

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import reikai.data.chapter.UnavailableChapter
import reikai.domain.entry.EntryId
import reikai.presentation.ComposeTestHost

@RunWith(RobolectricTestRunner::class)
class UnavailableChaptersContentTest {

    @get:Rule
    val compose = createComposeRule()

    private val chapter = UnavailableChapter(
        owner = 1L,
        id = 7L,
        title = "Collected stories",
        source = "1",
        name = "Chapter 1",
        since = 900L,
        read = false,
        bookmark = true,
        progress = 3L,
    )

    private fun status(source: String, progress: String) =
        "$source • ${java.text.DateFormat.getDateInstance().format(
            java.util.Date(chapter.since),
        )} • Needs review • $progress"

    @Test
    fun `the same chapter id in each format keeps its own source and progress`() {
        val rows = listOf(
            UnavailableRow(EntryId.Manga(1L), chapter, "Source A"),
            UnavailableRow(EntryId.Novel(1L), chapter.copy(progress = 4200L, bookmark = false), "Source B"),
        )
        compose.setContent {
            ComposeTestHost { UnavailableChaptersContent(rows, showType = true, navigateUp = {}) }
        }

        compose.onNodeWithText(status("Source A", "Page: 4 • Bookmarked")).assertExists()
        compose.onNodeWithText(status("Source B", "42%")).assertExists()
    }

    @Test
    fun `a known page count survives in the review`() {
        val row = UnavailableRow(EntryId.Manga(1L), chapter.copy(pageCount = 200), "Source A")
        compose.setContent {
            ComposeTestHost { UnavailableChaptersContent(listOf(row), showType = false, navigateUp = {}) }
        }

        compose.onNodeWithText(status("Source A", "Page: 4/200 • Bookmarked")).assertExists()
    }

    @Test
    fun `a returning chapter leaves the review without stale progress`() {
        val row = UnavailableRow(EntryId.Manga(1L), chapter.copy(read = true, bookmark = false), "Source A")
        val rows = mutableStateOf(listOf(row))
        compose.setContent {
            ComposeTestHost { UnavailableChaptersContent(rows.value, showType = false, navigateUp = {}) }
        }
        compose.onNodeWithText(status("Source A", "Read")).assertExists()

        compose.runOnIdle { rows.value = emptyList() }

        compose.onNodeWithText("Chapter 1").assertDoesNotExist()
        compose.onNodeWithText("No unavailable chapters").assertExists()
    }
}
