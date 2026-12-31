package reikai.presentation.library

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import eu.kanade.presentation.library.DeleteLibraryMangaDialog
import io.kotest.matchers.shouldBe
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import reikai.presentation.ComposeTestHost

/** The library's delete dialog, read by each box's label, since a local selection drops the downloads row. */
@RunWith(RobolectricTestRunner::class)
class DeleteLibraryDialogTest {

    @get:Rule
    val compose = createComposeRule()

    @Test
    fun `selecting unprotected downloads does not claim any files are protected`() {
        val confirmed = mutableListOf<List<Boolean>>()
        compose.setContent {
            ComposeTestHost {
                DeleteLibraryMangaDialog(
                    containsLocalManga = false,
                    onDismissRequest = {},
                    onConfirm = { library, downloads, grouped, translations ->
                        confirmed += listOf(library, downloads, grouped, translations)
                    },
                )
            }
        }
        val warning = compose.onNodeWithText("Unavailable chapters", substring = true)
        warning.assertDoesNotExist()
        compose.onNodeWithText("Unprotected downloads").performClick()
        warning.assertDoesNotExist()
        compose.onNodeWithText("OK").performClick()
        confirmed shouldBe listOf(listOf(false, true, false, false))
    }

    @Test
    fun `Translated chapters on a local selection deletes translations and never downloads`() {
        val confirmed = mutableListOf<List<Boolean>>()
        compose.setContent {
            ComposeTestHost {
                DeleteLibraryMangaDialog(
                    containsLocalManga = true,
                    offersTranslations = true,
                    onDismissRequest = {},
                    onConfirm = { library, downloads, grouped, translations ->
                        confirmed += listOf(library, downloads, grouped, translations)
                    },
                )
            }
        }

        compose.onNodeWithText("Translated chapters").performClick()
        compose.onNodeWithText("OK").performClick()

        confirmed shouldBe listOf(listOf(false, false, false, true))
    }
}
