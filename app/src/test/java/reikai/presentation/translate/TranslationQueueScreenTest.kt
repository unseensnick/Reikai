package reikai.presentation.translate

import android.content.Context
import android.content.ContextWrapper
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import mihon.app.di.AppGraph
import mihon.core.metro.GraphProvider
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import reikai.domain.entry.EntryId
import reikai.domain.library.StoredType
import reikai.presentation.ComposeTestHost
import reikai.translate.ChapterKey
import reikai.translate.ModelsState
import reikai.translate.QueueEntry
import reikai.translate.QueueState
import reikai.translate.page.model.PageModels

/** The translation queue lists what waits by series, each chapter removable. */
@RunWith(RobolectricTestRunner::class)
class TranslationQueueScreenTest {

    @get:Rule
    val compose = createComposeRule()

    @Test
    fun `chapters are grouped by series in reading order, a manga apart from a novel, the running one once`() {
        val manga = StoredType.MANGA
        val tasks = listOf(
            QueueEntry(id = 1, seriesId = 1, chapterId = 12, sourceOrder = 2),
            QueueEntry(id = 2, seriesId = 1, chapterId = 12, sourceOrder = 0, type = manga),
            QueueEntry(id = 3, seriesId = 1, chapterId = 11, sourceOrder = 1),
        )
        val running = QueueEntry(id = 0, seriesId = 1, chapterId = 12, sourceOrder = 2)
        val novel = { id: Long -> ChapterKey(StoredType.NOVELS, id) }

        val series = waitingSeries(
            listOf(running) + tasks,
            now = setOf(novel(12)),
            titles = mapOf(EntryId.Novel(1) to "A", EntryId.Manga(1) to "B"),
            names = mapOf(novel(11) to "One", novel(12) to "Two", ChapterKey(manga, 12) to "Page"),
        ) { it }

        series shouldBe listOf(
            WaitingSeries(
                EntryId.Novel(1),
                "A",
                listOf(WaitingChapter(novel(11), "One"), WaitingChapter(novel(12), "Two", QueueRowStatus.Translating)),
            ),
            WaitingSeries(EntryId.Manga(1), "B", listOf(WaitingChapter(ChapterKey(manga, 12), "Page"))),
        )
    }

    @Test
    fun `a merged series' members are listed once, under the series the group is listed as`() {
        val tasks = listOf(
            QueueEntry(id = 1, seriesId = 2, chapterId = 40, sourceOrder = 0),
            QueueEntry(id = 2, seriesId = 3, chapterId = 41, sourceOrder = 1),
        )
        val novel = { id: Long -> ChapterKey(StoredType.NOVELS, id) }

        val series = waitingSeries(
            tasks,
            now = emptySet(),
            titles = mapOf(EntryId.Novel(2) to "Merged"),
            names = mapOf(novel(40) to "Forty", novel(41) to "Forty-one"),
        ) { EntryId.Novel(2) }

        series shouldBe listOf(
            WaitingSeries(
                EntryId.Novel(2),
                "Merged",
                listOf(WaitingChapter(novel(40), "Forty"), WaitingChapter(novel(41), "Forty-one")),
            ),
        )
    }

    @Test
    fun `an empty queue says so and offers no pause or clear`() {
        show(TranslationQueueState())

        compose.onNodeWithText("Nothing waiting to be translated").assertExists()
        compose.onNodeWithText("Clear").assertDoesNotExist()
        compose.onNodeWithText("Pause").assertDoesNotExist()
    }

    @Test
    fun `a queue an engine ran away on says why it paused`() {
        val waiting = WaitingChapter(ChapterKey(StoredType.NOVELS, 11), "One")
        show(
            TranslationQueueState(
                listOf(WaitingSeries(EntryId.Novel(1), "A", listOf(waiting))),
                paused = true,
                ranAway = true,
            ),
        )

        compose.onNodeWithText("Paused: the engine's answers keep", substring = true).assertExists()
    }

    @Test
    fun `a paused queue offers Resume with nothing in it, and no Retry for what failed`() {
        var state by mutableStateOf(TranslationQueueState(paused = true))
        compose.setContent {
            ComposeTestHost { TranslationQueueContent(state, {}, {}, {}, {}, {}, {}) }
        }
        compose.onNodeWithText("Resume").assertExists()
        compose.onNodeWithText("Clear").assertDoesNotExist()

        state = state.copy(hasFailed = true)

        compose.onNodeWithText("Resume").assertExists()
        compose.onNodeWithText("Retry").assertDoesNotExist()
    }

    @Test
    fun `each chapter is removed by its own button, the one translating now included`() {
        val removed = mutableListOf<ChapterKey>()
        val one = ChapterKey(StoredType.MANGA, 11)
        val two = ChapterKey(StoredType.MANGA, 12)
        show(
            TranslationQueueState(
                listOf(
                    WaitingSeries(
                        EntryId.Manga(1),
                        "A",
                        listOf(
                            WaitingChapter(one, "One", QueueRowStatus.Translating),
                            WaitingChapter(two, "Two"),
                        ),
                    ),
                ),
            ),
            onRemove = { removed += it },
        )

        compose.onAllNodesWithContentDescription("Remove")[1].performClick()
        compose.onAllNodesWithContentDescription("Remove")[0].performClick()

        compose.onNodeWithText("Translating now").assertExists()
        removed shouldBe listOf(two, one)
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
                            WaitingChapter(failed, "One", QueueRowStatus.Failed(QueueState.Failed.of(null))),
                            WaitingChapter(ChapterKey(StoredType.NOVELS, 12), "Two"),
                        ),
                    ),
                ),
                hasFailed = true,
            ),
            onRetry = { retried = it },
        )

        compose.onAllNodesWithContentDescription("Retry")[0].performClick()

        compose.onNodeWithText("Part of this chapter wasn't translated").assertExists()
        retried shouldBe failed
    }

    @Test
    fun `a manga chapter held on page models whose download failed offers Retry above the list`() {
        val models = mockk<PageModels>(relaxed = true)
        compose.setContent {
            CompositionLocalProvider(
                LocalContext provides QueueGraphed(ApplicationProvider.getApplicationContext(), models),
            ) {
                ComposeTestHost {
                    TranslationQueueContent(TranslationQueueState(models = ModelsState.FAILED), {
                    }, {}, {}, {}, {}, {})
                }
            }
        }

        compose.onNodeWithText("Page models could not be downloaded").assertExists()
        compose.onNodeWithText("Retry").performClick()

        verify { models.download() }
    }

    @Test
    fun `a running queue pauses from the bar and a paused one resumes`() {
        val ran = mutableListOf<String>()
        val chapter = ChapterKey(StoredType.NOVELS, 1)
        val waiting = listOf(WaitingSeries(EntryId.Novel(1), "A", listOf(WaitingChapter(chapter, "One"))))
        var paused by mutableStateOf(false)
        compose.setContent {
            ComposeTestHost {
                TranslationQueueContent(
                    TranslationQueueState(waiting, paused),
                    {},
                    {},
                    { ran += "pause" },
                    { ran += "resume" },
                    {},
                    {},
                )
            }
        }

        compose.onNodeWithText("Pause").performClick()
        paused = true
        compose.onNodeWithText("Resume").performClick()

        ran shouldBe listOf("pause", "resume")
    }

    private fun show(
        state: TranslationQueueState,
        onRemove: (ChapterKey) -> Unit = {},
        onRetry: (ChapterKey?) -> Unit = {},
    ) = compose.setContent {
        ComposeTestHost { TranslationQueueContent(state, onRemove, onRetry, {}, {}, {}, {}) }
    }
}

private class QueueGraphed(base: Context, models: PageModels) :
    ContextWrapper(base),
    GraphProvider<AppGraph> {
    override val graph: AppGraph = mockk(relaxed = true) { every { pageModels } returns models }

    override fun getApplicationContext(): Context = this
}
