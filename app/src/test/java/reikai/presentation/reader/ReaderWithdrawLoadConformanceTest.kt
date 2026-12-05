package reikai.presentation.reader

import io.kotest.matchers.shouldBe
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import reikai.util.resetVirtualDispatchers
import reikai.util.virtualDispatchers
import java.util.Collections

/**
 * Cancel withdraws a pick or a step rather than stopping its fetch, pinned once over both providers: the
 * withdrawn load never lands, even when its fetch succeeds later, leaves the chapter it would have left
 * unstamped, reports nothing if it fails, and never withdraws a newer one.
 */
class ReaderWithdrawLoadConformanceTest {

    @BeforeEach
    fun setUp() {
        virtualDispatchers()
    }

    @AfterEach
    fun tearDown() = resetVirtualDispatchers()

    @ParameterizedTest(name = "{0}")
    @MethodSource("probes")
    fun `a withdrawn step never lands even when its fetch succeeds`(probe: ReaderWithdrawProbe) = runTest {
        probe.withdrawnStep(this, fetchFails = false).stayedOnFirst shouldBe true
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("probes")
    fun `the reader is idle the moment a step is withdrawn`(probe: ReaderWithdrawProbe) = runTest {
        probe.withdrawnStep(this, fetchFails = false).stateAtWithdraw shouldBe ReaderLoadState.Idle
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("probes")
    fun `a withdrawn step stamps nothing into history`(probe: ReaderWithdrawProbe) = runTest {
        probe.withdrawnStep(this, fetchFails = false).history shouldBe emptyList()
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("probes")
    fun `a withdrawn step that fails later reports nothing`(probe: ReaderWithdrawProbe) = runTest {
        probe.withdrawnStep(this, fetchFails = true).stateAfter shouldBe ReaderLoadState.Idle
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("probes")
    fun `withdrawing an older step leaves a newer pick to land`(probe: ReaderWithdrawProbe) = runTest {
        probe.newerPickLandsAfterOlderWithdrawn(this) shouldBe true
    }

    companion object {
        const val FIRST = 1L
        const val SECOND = 2L
        const val THIRD = 3L

        @JvmStatic
        fun probes() = listOf(MangaWithdrawProbe(), NovelWithdrawProbe())
    }
}

/** What a withdrawn step left: the state as it was withdrawn and after its fetch ended, and the chapter on screen. */
data class WithdrawOutcome(
    val stateAtWithdraw: ReaderLoadState,
    val stateAfter: ReaderLoadState,
    val stayedOnFirst: Boolean,
    val history: List<Long>,
)

/** One content type's provider over a series of three chapters, opened at the first. */
interface ReaderWithdrawProbe {

    /** Steps from the first chapter to the second with its fetch held, withdraws it, then lets the fetch end. */
    suspend fun withdrawnStep(scope: TestScope, fetchFails: Boolean): WithdrawOutcome

    /** Steps to the second chapter, picks the third, both held, withdraws the step, then lets both end: whether the third lands. */
    suspend fun newerPickLandsAfterOlderWithdrawn(scope: TestScope): Boolean
}

class MangaWithdrawProbe : ReaderWithdrawProbe {

    override fun toString() = "manga"

    override suspend fun withdrawnStep(scope: TestScope, fetchFails: Boolean): WithdrawOutcome =
        MangaReaderViewModelHarness.create().use { harness ->
            val manga = harness.manga(1L, source = 100L, title = "Series")
            listOf(1.0, 2.0, 3.0).forEachIndexed { i, number -> harness.chapter(i + 1L, manga, number) }
            val gate = CompletableDeferred<Unit>()
            val failing = Collections.synchronizedSet(mutableSetOf<Long>())
            harness.open(
                manga,
                ReaderWithdrawLoadConformanceTest.FIRST,
                failing = failing,
                holding = mapOf(ReaderWithdrawLoadConformanceTest.SECOND to gate),
            ) { model, _ ->
                val provider = provider(model)
                scope.launch { provider.nextChapter() }
                settled(model) { it.isLoadingAdjacentChapter }

                provider.withdrawLoad(ReaderWithdrawLoadConformanceTest.SECOND)
                val atWithdraw = provider.loadState.first()
                if (fetchFails) failing += ReaderWithdrawLoadConformanceTest.SECOND
                gate.complete(Unit)
                scope.advanceUntilIdle()

                WithdrawOutcome(
                    stateAtWithdraw = atWithdraw,
                    stateAfter = provider.loadState.first(),
                    stayedOnFirst =
                    model.state.value.currentChapter?.chapter?.id == ReaderWithdrawLoadConformanceTest.FIRST,
                    history = harness.historyOf(manga.id),
                )
            }
        }

    override suspend fun newerPickLandsAfterOlderWithdrawn(scope: TestScope): Boolean =
        MangaReaderViewModelHarness.create().use { harness ->
            val manga = harness.manga(1L, source = 100L, title = "Series")
            listOf(1.0, 2.0, 3.0).forEachIndexed { i, number -> harness.chapter(i + 1L, manga, number) }
            val second = CompletableDeferred<Unit>()
            val third = CompletableDeferred<Unit>()
            harness.open(
                manga,
                ReaderWithdrawLoadConformanceTest.FIRST,
                holding = mapOf(
                    ReaderWithdrawLoadConformanceTest.SECOND to second,
                    ReaderWithdrawLoadConformanceTest.THIRD to third,
                ),
            ) { model, _ ->
                val provider = provider(model)
                scope.launch { provider.nextChapter() }
                scope.advanceUntilIdle()
                provider.chapterList.open(ReaderWithdrawLoadConformanceTest.THIRD)
                scope.advanceUntilIdle()

                provider.withdrawLoad(ReaderWithdrawLoadConformanceTest.SECOND)
                second.complete(Unit)
                third.complete(Unit)
                scope.advanceUntilIdle()

                model.state.value.currentChapter?.chapter?.id == ReaderWithdrawLoadConformanceTest.THIRD
            }
        }

    private fun provider(model: eu.kanade.tachiyomi.ui.reader.ReaderViewModel) = MangaReaderProvider(
        viewModel = model,
        readerPreferences = eu.kanade.tachiyomi.ui.reader.setting.ReaderPreferences(
            tachiyomi.core.common.preference.InMemoryPreferenceStore(),
        ),
        downloadManager = mockk(relaxed = true),
        titleWords = EnglishChapterTitleWords,
    )
}

class NovelWithdrawProbe : ReaderWithdrawProbe {

    override fun toString() = "novel"

    override suspend fun withdrawnStep(scope: TestScope, fetchFails: Boolean): WithdrawOutcome =
        NovelReaderViewModelHarness.create(scope.testScheduler).use { harness ->
            val source = harness.source("src")
            val novel = harness.novel(source)
            val first = harness.chapter(novel, 1.0)
            val second = harness.chapter(novel, 2.0)
            harness.chapter(novel, 3.0)
            // Held from the start, so the warm of the next chapter cannot have it cached before the step
            val gate = CompletableDeferred<Unit>()
            source.holding[second.url] = gate
            val provider = provider(harness, harness.open(novel, first.id))
            scope.advanceUntilIdle()
            val _ = provider.nextChapter()
            scope.advanceUntilIdle()

            provider.withdrawLoad(second.id)
            scope.advanceUntilIdle()
            val atWithdraw = provider.loadState.first()
            if (fetchFails) source.failing += second.url
            gate.complete(Unit)
            scope.advanceUntilIdle()

            WithdrawOutcome(
                stateAtWithdraw = atWithdraw,
                stateAfter = provider.loadState.first(),
                stayedOnFirst = provider.viewModel.chapter.value?.chapterId == first.id,
                history = harness.historyOf(novel),
            )
        }

    override suspend fun newerPickLandsAfterOlderWithdrawn(scope: TestScope): Boolean =
        NovelReaderViewModelHarness.create(scope.testScheduler).use { harness ->
            val source = harness.source("src")
            val novel = harness.novel(source)
            val first = harness.chapter(novel, 1.0)
            val second = harness.chapter(novel, 2.0)
            val third = harness.chapter(novel, 3.0)
            val secondGate = CompletableDeferred<Unit>()
            val thirdGate = CompletableDeferred<Unit>()
            source.holding[second.url] = secondGate
            source.holding[third.url] = thirdGate
            val provider = provider(harness, harness.open(novel, first.id))
            scope.advanceUntilIdle()
            val _ = provider.nextChapter()
            scope.advanceUntilIdle()
            provider.chapterList.open(third.id)
            scope.advanceUntilIdle()

            provider.withdrawLoad(second.id)
            scope.advanceUntilIdle()
            secondGate.complete(Unit)
            thirdGate.complete(Unit)
            scope.advanceUntilIdle()

            provider.viewModel.chapter.value?.chapterId == third.id
        }

    private fun provider(harness: NovelReaderViewModelHarness, model: NovelReaderViewModel) = NovelReaderProvider(
        viewModel = model,
        novelPreferences = harness.novelPreferences,
        fontManager = mockk(),
        imageRequests = mockk(),
        titleWords = EnglishChapterTitleWords,
        translationPreferences = mockk(),
    )
}
