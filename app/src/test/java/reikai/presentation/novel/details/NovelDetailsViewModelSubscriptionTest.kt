package reikai.presentation.novel.details

import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import reikai.presentation.reader.NovelReaderViewModelHarness
import reikai.util.resetVirtualDispatchers
import reikai.util.virtualDispatchers

/**
 * A merged novel's details list follows its siblings' chapter rows live. The subscription window itself is
 * DetailsStateSubscriptionConformanceTest's. IO and Default are pointed at the test dispatcher to keep time
 * virtual.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class NovelDetailsViewModelSubscriptionTest {

    private val dispatcher = StandardTestDispatcher()

    @BeforeEach
    fun setUp() {
        virtualDispatchers(dispatcher)
    }

    @AfterEach
    fun tearDown() {
        unmockkAll()
        resetVirtualDispatchers()
    }

    @Test
    fun `hiding a group on one chip lets another source supply its merged chapter`() = runTest(dispatcher) {
        NovelReaderViewModelHarness.create(testScheduler).use { harness ->
            val first = harness.novel(harness.source("alpha"))
            val second = harness.novel(harness.source("beta"))
            harness.chapter(first, 6.0, scanlator = "Team")
            val kept = harness.chapter(second, 6.0, scanlator = "Team")
            harness.merge(first, second)
            val model = harness.openDetails(first)
            advanceUntilIdle()
            model.selectSource(first)
            advanceUntilIdle()
            model.setExcludedScanlators(setOf("Team"))
            advanceUntilIdle()
            model.selectSource(null)
            advanceUntilIdle()

            val loaded = model.state.value as NovelDetailsState.Loaded
            loaded.chapters.map { it.id } shouldBe listOf(kept.id)
            loaded.scanlators.excluded shouldBe emptySet()
        }
    }

    @Test
    fun `excluding unnamed chapters keeps the group available to restore`() = runTest(dispatcher) {
        NovelReaderViewModelHarness.create(testScheduler).use { harness ->
            val novel = harness.novel(harness.source("alpha"))
            harness.chapter(novel, 1.0)
            val kept = harness.chapter(novel, 2.0, scanlator = "Unknown")
            val model = harness.openDetails(novel)
            advanceUntilIdle()
            model.setExcludedScanlators(setOf(""))
            advanceUntilIdle()

            val loaded = model.state.value as NovelDetailsState.Loaded
            loaded.chapters.map { it.id } shouldBe listOf(kept.id)
            loaded.scanlators.available shouldBe setOf("", "Unknown")
            loaded.scanlators.excluded shouldBe setOf("")
        }
    }

    @Test
    fun `a chapter read on a merged sibling reads as read on the All view`() = runTest(dispatcher) {
        NovelReaderViewModelHarness.create(testScheduler).use { harness ->
            val leading = harness.novel(harness.source("alpha"))
            val other = harness.novel(harness.source("beta"))
            harness.chapter(leading, 6.0)
            val otherCopy = harness.chapter(other, 6.0)
            harness.merge(leading, other)
            val model = harness.openDetails(leading, shown = false)
            backgroundScope.launch { model.state.collect {} }
            advanceUntilIdle()

            harness.markRead(otherCopy)
            advanceUntilIdle()

            val loaded = model.state.value as NovelDetailsState.Loaded
            val row = loaded.chapters.single()
            (loaded.mergeSources.size to loaded.marks.isRead(row.id, row.read)) shouldBe (2 to true)
        }
    }

    @Test
    fun `showing hidden chapters renders the list again without opening its chapter queries again`() =
        runTest(dispatcher) {
            NovelReaderViewModelHarness.create(testScheduler).use { harness ->
                val leading = harness.novel(harness.source("alpha"))
                val other = harness.novel(harness.source("beta"))
                val hidden = harness.chapter(leading, 1.0).id
                harness.chapter(leading, 2.0)
                harness.chapter(other, 3.0)
                harness.merge(leading, other)
                val model = harness.openDetails(leading)
                advanceUntilIdle()
                model.toggleSelection(hidden, fromLongPress = false, shown = listOf(hidden))
                model.hideSelected()
                advanceUntilIdle()
                (model.state.value as NovelDetailsState.Loaded).chapters.map { it.id } shouldNotContain hidden
                val opened = harness.chapterQueryStarts.get()

                model.toggleShowHidden()
                advanceUntilIdle()

                (model.state.value as NovelDetailsState.Loaded).chapters.map { it.id } shouldContain hidden
                harness.chapterQueryStarts.get() shouldBe opened
            }
        }
}
