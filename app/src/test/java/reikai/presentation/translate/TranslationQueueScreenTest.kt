package reikai.presentation.translate

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import io.kotest.matchers.shouldBe
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import reikai.domain.entry.EntryId
import reikai.domain.library.StoredType
import reikai.novel.translate.ChapterKey
import reikai.novel.translate.QueueFailure
import reikai.novel.translate.TranslationTask
import reikai.presentation.ComposeTestHost

/** The translation queue lists what waits by series, each chapter removable. */
@RunWith(RobolectricTestRunner::class)
class TranslationQueueScreenTest {

    @get:Rule
    val compose = createComposeRule()

    @Test
    fun `chapters are grouped by series in reading order, a manga apart from a novel, the running one once`() {
        val manga = StoredType.MANGA
        val tasks = listOf(
            TranslationTask(id = 1, seriesId = 1, chapterId = 12, sourceOrder = 2),
            TranslationTask(id = 2, seriesId = 1, chapterId = 12, sourceOrder = 0, type = manga),
            TranslationTask(id = 3, seriesId = 1, chapterId = 11, sourceOrder = 1),
        )
        val running = TranslationTask(id = 0, seriesId = 1, chapterId = 12, sourceOrder = 2)
        val novel = { id: Long -> ChapterKey(StoredType.NOVELS, id) }

        val series = waitingSeries(
            listOf(running) + tasks,
            now = setOf(novel(12)),
            titles = mapOf(EntryId.Novel(1) to "A", EntryId.Manga(1) to "B"),
            names = mapOf(novel(11) to "One", novel(12) to "Two", ChapterKey(manga, 12) to "Page"),
        )

        series shouldBe listOf(
            WaitingSeries(
                EntryId.Novel(1),
                "A",
                listOf(WaitingChapter(novel(11), "One", false), WaitingChapter(novel(12), "Two", true)),
            ),
            WaitingSeries(EntryId.Manga(1), "B", listOf(WaitingChapter(ChapterKey(manga, 12), "Page", false))),
        )
    }

    @Test
    fun `an empty queue says so and offers no pause or clear`() {
        show(TranslationQueueState())

        compose.onNodeWithText("Nothing waiting to be translated").assertExists()
        compose.onNodeWithText("Clear").assertDoesNotExist()
    }

    @Test
    fun `each chapter is removed by its own button, the one translating now included`() {
        var removed: ChapterKey? = null
        val one = ChapterKey(StoredType.MANGA, 11)
        show(
            TranslationQueueState(
                listOf(
                    WaitingSeries(
                        EntryId.Manga(1),
                        "A",
                        listOf(
                            WaitingChapter(one, "One", true),
                            WaitingChapter(ChapterKey(StoredType.MANGA, 12), "Two", false),
                        ),
                    ),
                ),
            ),
            onRemove = { removed = it },
        )

        compose.onAllNodesWithContentDescription("Remove")[0].performClick()

        compose.onNodeWithText("Translating now").assertExists()
        removed shouldBe one
    }

    @Test
    fun `a chapter that failed says why, and its Retry tries that chapter again`() {
        var retried: ChapterKey? = null
        val failed = ChapterKey(StoredType.NOVELS, 11)
        show(
            TranslationQueueState(
                listOf(
                    WaitingSeries(
                        EntryId.Novel(1),
                        "A",
                        listOf(
                            WaitingChapter(failed, "One", false, QueueFailure.PagesMissing),
                            WaitingChapter(ChapterKey(StoredType.NOVELS, 12), "Two", false),
                        ),
                    ),
                ),
                hasFailed = true,
            ),
            onRetry = { retried = it },
        )

        compose.onAllNodesWithContentDescription("Retry")[0].performClick()

        compose.onNodeWithText("Some pages were not translated").assertExists()
        retried shouldBe failed
    }

    private fun show(
        state: TranslationQueueState,
        onRemove: (ChapterKey) -> Unit = {},
        onRetry: (ChapterKey?) -> Unit = {},
    ) = compose.setContent {
        ComposeTestHost { TranslationQueueContent(state, onRemove, onRetry, {}, {}, {}, {}) }
    }
}
