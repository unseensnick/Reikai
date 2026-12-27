package reikai.translate

import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import mihon.app.di.ReikaiBindings
import org.junit.jupiter.api.Test
import reikai.domain.entry.EntryId
import reikai.domain.library.StoredType
import reikai.domain.translate.TranslationPreferences
import reikai.translate.engine.TranslationResult.ErrorCode
import tachiyomi.core.common.preference.InMemoryPreferenceStore

/** What the queue is told for as long as the app runs, as the graph wires it. */
class TranslationQueueBindingTest {

    private val stored = TranslationPreferences(InMemoryPreferenceStore())
    private val preferences = mockk<TranslationPreferences> {
        every { queuePaused() } returns stored.queuePaused()
        every { queueRanAway() } returns stored.queueRanAway()
        every { enabled() } returns stored.enabled()
    }
    private val replans = MutableSharedFlow<Replan>()
    private val whole = MutableSharedFlow<ChapterKey>()
    private val translation = mockk<ChapterTranslationService> {
        every { replans } returns this@TranslationQueueBindingTest.replans
        every { whole } returns this@TranslationQueueBindingTest.whole
    }

    private fun TestScope.queue() = ReikaiBindings.providesTranslationQueue(
        subjects = emptyList(),
        store = mockk(relaxed = true) {
            coEvery { load() } returns
                listOf(QueueEntry(1, 1, 10, 1, state = QueueState.Failed.of(ErrorCode.NETWORK_ERROR)))
        },
        preferences,
        translation,
        engines = mockk(relaxed = true),
        planning = mockk(relaxed = true),
        taps = TranslationTaps(),
        context = mockk(relaxed = true),
        scope = backgroundScope,
    )

    @Test
    fun `a finished chapter the queue fails on is passed over, and the next one is settled`() = runTest {
        val broken = ChapterKey(StoredType.NOVELS, 5)
        val chapter = ChapterKey(StoredType.NOVELS, 10)
        every { translation.wholeRun(broken) } throws IllegalStateException("database is locked")
        every { translation.wholeRun(chapter) } answers { WholeRun(EntryId.Novel(1), Tap.tick()) }
        val queue = queue()
        queue.restore()
        runCurrent()

        whole.emit(broken)
        whole.emit(chapter)
        runCurrent()

        queue.failed.value shouldBe emptyList()
    }

    @Test
    fun `a change the queue fails on is passed over, and the next one is taken`() = runTest {
        var asked = 0
        every { preferences.enabled() } answers {
            if (asked++ == 0) error("not read") else stored.enabled()
        }
        val _ = queue()
        runCurrent()

        replans.emit(Replan.All)
        replans.emit(Replan.All)
        runCurrent()

        (asked > 1) shouldBe true
    }
}
