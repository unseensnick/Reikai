package reikai.presentation.translate

import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import reikai.domain.entry.EntryId
import reikai.domain.library.StoredType
import reikai.domain.translate.GlossaryName
import reikai.domain.translate.GlossaryTerm
import reikai.domain.translate.TranslationPreferences
import reikai.domain.translate.TranslationPrompt
import reikai.presentation.ComposeTestHost
import reikai.presentation.recents.EmittingPreferenceStore
import reikai.translate.ChapterKey
import reikai.translate.QueueEntry
import reikai.translate.TranslationQueue

/** Each removal of the translation screens goes at once and offers an Undo that brings back what it took. */
@RunWith(ParameterizedRobolectricTestRunner::class)
class RemovalUndoTest(private val removal: Removal) {

    @get:Rule
    val compose = createComposeRule()

    /** A screen, the taps that remove something on it, and whether that is there now. */
    class Drawn(val content: @Composable () -> Unit, val isThere: () -> Boolean)

    enum class Removal(val draw: () -> Drawn, val remove: (ComposeContentTestRule) -> Unit) {
        PROMPT(::promptList, { it.onNodeWithContentDescription("Delete").performClick() }),
        NAME(
            ::glossary,
            {
                it.onNodeWithText("Leon").performClick()
                it.onNodeWithText("Delete").performClick()
            },
        ),
        QUEUE_FROM_DOWNLOADS(::downloadsRow, { it.onNodeWithText("Clear").performClick() }),
        QUEUE_FROM_ITS_SCREEN(::queueScreen, { it.onNodeWithText("Clear").performClick() }),
    }

    @Test
    fun `an Undo brings back what was removed`() {
        val drawn = removal.draw()
        compose.setContent { drawn.content() }

        removal.remove(compose)
        compose.waitForIdle()
        val left = drawn.isThere()
        compose.onNodeWithText("Undo").performClick()
        compose.waitForIdle()

        left shouldBe false
        drawn.isThere() shouldBe true
    }

    companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun removals() = Removal.entries

        // The one prompt that can be deleted, picked for Improve English
        private fun promptList(): Drawn {
            val preferences = TranslationPreferences(EmittingPreferenceStore())
            preferences.improveEnglish().set(TranslationPrompt.POLISH)
            val model = PromptListModel(preferences)
            return Drawn({
                ComposeTestHost(viewModels = mapOf(PromptListModel::class to { model })) { PromptListScreen() }
            }) {
                preferences.prompts().get() == TranslationPrompt.BUILT_IN &&
                    preferences.improveEnglish().get() == TranslationPrompt.POLISH
            }
        }

        private fun glossary(): Drawn {
            val name = GlossaryName("Leon", listOf(GlossaryTerm("레온", "Leon")))
            val held = MutableStateFlow(listOf(NameGroup("", listOf(name))))
            val model = mockk<GlossaryModel>(relaxed = true) {
                every { terms } returns MutableStateFlow(name.spellings)
                every { groups } returns held
                every { proposals } returns MutableStateFlow(emptyList())
                every { characterOffers } returns MutableStateFlow(emptyList())
                every { query } returns MutableStateFlow("")
                every { own } returns MutableStateFlow(null)
                every { ownLanguage } returns MutableStateFlow(null)
                every { ownKinds } returns MutableStateFlow(null)
                every { delete(name) } answers { held.value = emptyList() }
                every { undelete(name) } answers { held.value = listOf(NameGroup("", listOf(name))) }
            }
            val factory = object : GlossaryModel.Factory {
                override fun create(entry: EntryId) = model
            }
            return Drawn({
                ComposeTestHost(assistedFactories = mapOf(GlossaryModel.Factory::class to { factory })) {
                    GlossaryScreen(EntryId.Novel(1))
                }
            }) { held.value.isNotEmpty() }
        }

        // The row goes with its queue, so the Undo must not go with the row
        private fun downloadsRow(): Drawn {
            val entries = listOf(QueueEntry(1, seriesId = 1, chapterId = 11, sourceOrder = 0))
            val held = MutableStateFlow(entries)
            val queue = mockk<TranslationQueue>(relaxed = true) {
                every { queued } returns held
                every { failed } returns MutableStateFlow(emptyList())
                every { paused } returns MutableStateFlow(false)
                every { stoppedRunaway } returns MutableStateFlow(false)
                every { notSaved } returns MutableStateFlow(false)
                coEvery { clear() } answers { held.value = emptyList() }
                coEvery { undoClear() } answers { held.value = entries }
            }
            val preferences = TranslationPreferences(EmittingPreferenceStore()).apply { enabled().set(true) }
            val model = TranslationQueueModel(queue, preferences, CoroutineScope(Dispatchers.Unconfined))
            return Drawn({
                ComposeTestHost(viewModels = mapOf(TranslationQueueModel::class to { model })) {
                    val snackbarHostState = remember { SnackbarHostState() }
                    Scaffold(snackbarHost = { SnackbarHost(snackbarHostState) }) { padding ->
                        val _ = padding
                        TranslationQueueSection(snackbarHostState)
                    }
                }
            }) { held.value.isNotEmpty() }
        }

        private fun queueScreen(): Drawn {
            val chapter = WaitingChapter(ChapterKey(StoredType.NOVELS, 11), "Chapter 11")
            val full = TranslationQueueState(listOf(WaitingSeries(EntryId.Novel(1), "Novel", listOf(chapter))))
            val held = MutableStateFlow(full)
            val model = mockk<TranslationQueueScreenModel>(relaxed = true) {
                every { state } returns held
                every { asking } returns MutableStateFlow(null)
                every { clear() } answers { held.value = TranslationQueueState() }
                every { undoClear() } answers { held.value = full }
            }
            return Drawn({
                ComposeTestHost(viewModels = mapOf(TranslationQueueScreenModel::class to { model })) {
                    TranslationQueueScreen()
                }
            }) { held.value == full }
        }
    }
}
