package reikai.presentation.translate

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import io.kotest.matchers.shouldBe
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import reikai.novel.translate.TranslationTask
import reikai.presentation.ComposeTestHost

/** The translation queue lists what waits by novel, each removable but the one translating now. */
@RunWith(RobolectricTestRunner::class)
class TranslationQueueScreenTest {

    @get:Rule
    val compose = createComposeRule()

    @Test
    fun `chapters are grouped by novel in reading order, the running one shown once and marked`() {
        val tasks = listOf(
            TranslationTask(id = 1, novelId = 1, chapterId = 12, sourceOrder = 2),
            TranslationTask(id = 2, novelId = 2, chapterId = 20, sourceOrder = 0),
            TranslationTask(id = 3, novelId = 1, chapterId = 11, sourceOrder = 1),
        )
        val running = TranslationTask(id = 0, novelId = 1, chapterId = 12, sourceOrder = 2)

        val novels = waitingNovels(
            listOf(running) + tasks,
            now = 12,
            titles = mapOf(1L to "A", 2L to "B"),
            names = mapOf(11L to "One", 12L to "Two", 20L to "Other"),
        )

        novels shouldBe listOf(
            WaitingNovel(1, "A", listOf(WaitingChapter(11, "One", false), WaitingChapter(12, "Two", true))),
            WaitingNovel(2, "B", listOf(WaitingChapter(20, "Other", false))),
        )
    }

    @Test
    fun `an empty queue says so and offers no pause or clear`() {
        show(TranslationQueueState())

        compose.onNodeWithText("Nothing waiting to be translated").assertExists()
        compose.onNodeWithText("Clear").assertDoesNotExist()
    }

    @Test
    fun `a waiting chapter is removed by its own button, the one translating now has none`() {
        var removed: Long? = null
        show(
            TranslationQueueState(
                listOf(WaitingNovel(1, "A", listOf(WaitingChapter(11, "One", true), WaitingChapter(12, "Two", false)))),
            ),
            onRemove = { removed = it },
        )

        compose.onNodeWithContentDescription("Remove").performClick()

        compose.onNodeWithText("Translating now").assertExists()
        removed shouldBe 12L
    }

    private fun show(state: TranslationQueueState, onRemove: (Long) -> Unit = {}) = compose.setContent {
        ComposeTestHost { TranslationQueueContent(state, onRemove, {}, {}, {}, {}) }
    }
}
