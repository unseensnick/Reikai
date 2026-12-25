package reikai.presentation.translate

import androidx.compose.material3.SnackbarHostState
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import reikai.domain.translate.TranslationPreferences
import reikai.presentation.ComposeTestHost
import reikai.presentation.recents.EmittingPreferenceStore
import reikai.translate.HoldReason
import reikai.translate.QueueEntry
import reikai.translate.QueueState
import reikai.translate.TranslationQueue

/** Downloads shows a queue holding only failed chapters too, with Retry, rather than hiding it as empty. */
@RunWith(RobolectricTestRunner::class)
class TranslationQueueSectionTest {

    @get:Rule
    val compose = createComposeRule()

    @Test
    fun `a queue of failures alone shows with Retry, which tries them again`() {
        val queue = mockk<TranslationQueue>(relaxed = true) {
            every { queued } returns MutableStateFlow(emptyList())
            every { failed } returns MutableStateFlow(
                listOf(
                    QueueEntry(1, seriesId = 1, chapterId = 11, sourceOrder = 0, state = QueueState.Failed.of(null)),
                ),
            )
            every { paused } returns MutableStateFlow(false)
            every { notSaved } returns MutableStateFlow(false)
            every { stoppedRunaway } returns MutableStateFlow(false)
        }
        val preferences = TranslationPreferences(EmittingPreferenceStore()).apply { enabled().set(true) }
        val model = TranslationQueueModel(queue, preferences, CoroutineScope(Dispatchers.Unconfined))
        compose.setContent {
            ComposeTestHost(viewModels = mapOf(TranslationQueueModel::class to { model })) {
                TranslationQueueSection(SnackbarHostState())
            }
        }

        compose.onNodeWithText("1 chapter could not be translated").assertExists()
        compose.onNodeWithText("Retry").performClick()

        coVerify { queue.retry(null) }
    }

    // A Retry starts nothing while paused, and with no Resume the queue would stay so
    @Test
    fun `a paused queue offers Resume with nothing left to translate too`() {
        val failures = MutableStateFlow(
            listOf(QueueEntry(1, seriesId = 1, chapterId = 11, sourceOrder = 0, state = QueueState.Failed.of(null))),
        )
        val queue = mockk<TranslationQueue>(relaxed = true) {
            every { queued } returns MutableStateFlow(emptyList())
            every { failed } returns failures
            every { paused } returns MutableStateFlow(true)
            every { notSaved } returns MutableStateFlow(false)
            every { stoppedRunaway } returns MutableStateFlow(false)
        }
        val preferences = TranslationPreferences(EmittingPreferenceStore()).apply { enabled().set(true) }
        val model = TranslationQueueModel(queue, preferences, CoroutineScope(Dispatchers.Unconfined))
        compose.setContent {
            ComposeTestHost(viewModels = mapOf(TranslationQueueModel::class to { model })) {
                TranslationQueueSection(SnackbarHostState())
            }
        }
        compose.onNodeWithText("Retry").assertDoesNotExist()
        compose.onNodeWithText("Resume").assertExists()

        failures.value = emptyList()
        compose.onNodeWithText("Paused").assertExists()
        compose.onNodeWithText("Clear").assertDoesNotExist()
        compose.onNodeWithText("Resume").performClick()

        coVerify { queue.resume() }
    }

    @Test
    fun `a queue with chapters on hold says how many, so it does not read as only translating`() {
        val queue = mockk<TranslationQueue>(relaxed = true) {
            every { queued } returns MutableStateFlow(
                listOf(
                    QueueEntry(1, seriesId = 1, chapterId = 11, sourceOrder = 0),
                    QueueEntry(
                        2,
                        seriesId = 1,
                        chapterId = 12,
                        sourceOrder = 1,
                        state = QueueState.Held(HoldReason.CHARGES),
                    ),
                ),
            )
            every { failed } returns MutableStateFlow(emptyList())
            every { paused } returns MutableStateFlow(false)
            every { notSaved } returns MutableStateFlow(false)
            every { stoppedRunaway } returns MutableStateFlow(false)
        }
        val preferences = TranslationPreferences(EmittingPreferenceStore()).apply { enabled().set(true) }
        val model = TranslationQueueModel(queue, preferences, CoroutineScope(Dispatchers.Unconfined))

        compose.setContent {
            ComposeTestHost(viewModels = mapOf(TranslationQueueModel::class to { model })) {
                TranslationQueueSection(SnackbarHostState())
            }
        }

        compose.onNodeWithText("2 chapters left").assertExists()
        compose.onNodeWithText("1 chapter on hold").assertExists()
    }

    // A queue that could not be saved is lost at a restart, so it says so until a save lands
    @Test
    fun `a queue that could not be saved, or paused by itself, says so`() {
        val queue = mockk<TranslationQueue>(relaxed = true) {
            every { queued } returns
                MutableStateFlow(listOf(QueueEntry(1, seriesId = 1, chapterId = 11, sourceOrder = 0)))
            every { failed } returns MutableStateFlow(emptyList())
            every { paused } returns MutableStateFlow(false)
            every { notSaved } returns MutableStateFlow(true)
            every { stoppedRunaway } returns MutableStateFlow(true)
        }
        val preferences = TranslationPreferences(EmittingPreferenceStore()).apply { enabled().set(true) }
        val model = TranslationQueueModel(queue, preferences, CoroutineScope(Dispatchers.Unconfined))

        compose.setContent {
            ComposeTestHost(viewModels = mapOf(TranslationQueueModel::class to { model })) {
                TranslationQueueSection(SnackbarHostState())
            }
        }

        compose.onNodeWithText("The queue could not be saved, trying again").assertExists()
        compose.onNodeWithText("Paused: the engine's answers keep", substring = true).assertExists()
    }
}
