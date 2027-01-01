package reikai.presentation.reader

import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import reikai.domain.readinglog.NoReadingLog
import reikai.util.resetVirtualDispatchers
import reikai.util.virtualDispatchers
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant
import kotlin.time.TestTimeSource

/**
 * A step or a chapter-sheet pick stamps the chapter it leaves into history, with the time read in it,
 * before the next one starts its own session. Pinned once over both readers, on a wall clock the test
 * moves by [READ].
 */
class ReaderStepHistoryConformanceTest {

    interface Probe {
        /** Opens chapter 1 of two, reads it for [READ], moves to chapter 2 by a Next step or by a [pick], and
         *  answers the time History holds for chapter 1, null when it holds no row. */
        suspend fun timeReadInLeftChapter(scope: TestScope, pick: Boolean): Long?

        suspend fun historyAfterClearDuringPick(scope: TestScope): List<Long>

        /** Saves one session, which waits in the reading log for [firstLogged], then clears history and saves a
         *  second while it waits, and answers the lengths in [logged] once all three are done. */
        suspend fun loggedAroundClear(
            scope: TestScope,
            logged: List<Long>,
            firstLogged: CompletableDeferred<Unit>,
        ): List<Long>
    }

    @BeforeEach
    fun setUp() {
        virtualDispatchers()
        now = Instant.fromEpochMilliseconds(1_000_000_000_000L)
        mockkObject(Clock.System)
        every { Clock.System.now() } answers { now }
    }

    @AfterEach
    fun tearDown() {
        unmockkObject(Clock.System, NoReadingLog)
        resetVirtualDispatchers()
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("probes")
    fun `a Next step puts the chapter it leaves in history with the time read in it`(probe: Probe) = runTest {
        probe.timeReadInLeftChapter(this, pick = false) shouldBe READ.inWholeMilliseconds
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("probes")
    fun `a pick from the chapter sheet puts the chapter it leaves in history with the time read in it`(
        probe: Probe,
    ) = runTest {
        probe.timeReadInLeftChapter(this, pick = true) shouldBe READ.inWholeMilliseconds
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("probes")
    fun `a slow pick lands without stamping a chapter cleared while it loaded`(probe: Probe) = runTest {
        probe.historyAfterClearDuringPick(this) shouldBe emptyList()
    }

    /** Statistics count the log, so a session logged past the clear would bring back time the user removed. */
    @ParameterizedTest(name = "{0}")
    @MethodSource("probes")
    fun `a session still waiting to be saved when history is cleared is not logged`(probe: Probe) = runTest {
        val logged = mutableListOf<Long>()
        val firstLogged = CompletableDeferred<Unit>()
        mockkObject(NoReadingLog)
        coEvery { NoReadingLog.record(any(), any(), any(), any()) } coAnswers {
            logged += arg<Long>(3)
            firstLogged.await()
        }

        probe.loggedAroundClear(this, logged, firstLogged) shouldBe listOf(READ.inWholeMilliseconds)
    }

    companion object {
        val READ = 10.minutes

        @Volatile
        private var now = Instant.fromEpochMilliseconds(0L)

        /** The reader reading for [READ], by [time] as by the clock. */
        fun read(time: TestTimeSource) {
            now += READ
            time += READ
        }

        @JvmStatic
        fun probes() = listOf(MangaProbe(), NovelProbe())
    }

    class MangaProbe : Probe {
        override fun toString() = "manga"

        override suspend fun historyAfterClearDuringPick(scope: TestScope) =
            MangaReaderViewModelHarness.create().use { harness ->
                val manga = harness.manga(1L, source = 100L, title = "Series")
                harness.chapter(10L, manga, 1.0)
                val second = harness.chapter(20L, manga, 2.0)
                val gate = CompletableDeferred<Unit>()
                harness.open(manga, chapterId = 10L, holding = mapOf(second.id to gate)) { model, _ ->
                    model.restartReadTimer()
                    read(harness.readingTime)
                    model.loadNewChapterFromDialog(second)
                    settled(model) { it.isLoadingAdjacentChapter }
                    model.saveHistory()
                    scope.advanceUntilIdle()
                    harness.historyOf(manga.id) shouldBe listOf(10L)
                    harness.clearHistory() shouldBe true
                    gate.complete(Unit)
                    scope.advanceUntilIdle()
                    model.state.value.currentChapter?.chapter?.id shouldBe second.id
                    harness.historyOf(manga.id)
                }
            }

        override suspend fun loggedAroundClear(
            scope: TestScope,
            logged: List<Long>,
            firstLogged: CompletableDeferred<Unit>,
        ) = MangaReaderViewModelHarness.create().use { harness ->
            val manga = harness.manga(1L, source = 100L, title = "Series")
            harness.chapter(10L, manga, 1.0)
            harness.open(manga, chapterId = 10L) { model, _ ->
                model.restartReadTimer()
                read(harness.readingTime)
                model.saveHistory()
                scope.advanceUntilIdle()
                val cleared = scope.async { harness.clearHistory() }
                scope.advanceUntilIdle()
                model.restartReadTimer()
                read(harness.readingTime)
                model.saveHistory()
                scope.advanceUntilIdle()
                firstLogged.complete(Unit)
                cleared.await() shouldBe true
                scope.advanceUntilIdle()
                logged.toList()
            }
        }

        override suspend fun timeReadInLeftChapter(scope: TestScope, pick: Boolean): Long? =
            MangaReaderViewModelHarness.create().use { harness ->
                val manga = harness.manga(1L, source = 100L, title = "Series")
                harness.chapter(10L, manga, 1.0)
                val second = harness.chapter(20L, manga, 2.0)
                harness.open(manga, chapterId = 10L) { model, _ ->
                    model.restartReadTimer()
                    read(harness.readingTime)
                    if (pick) {
                        model.loadNewChapterFromDialog(second)
                        settled(model) { it.viewerChapters?.currChapter?.chapter?.id == 20L }
                    } else {
                        val _ = model.loadNextChapter()
                    }
                    harness.readTimeOf(manga.id, 10L)
                }
            }
    }

    class NovelProbe : Probe {
        override fun toString() = "novel"

        override suspend fun historyAfterClearDuringPick(scope: TestScope) =
            NovelReaderViewModelHarness.create(scope.testScheduler).use { harness ->
                val source = harness.source("src")
                val novel = harness.novel(source)
                val first = harness.chapter(novel, 1.0)
                val second = harness.chapter(novel, 2.0)
                val gate = CompletableDeferred<Unit>()
                source.holding[second.url] = gate
                val model = harness.open(novel, first.id)
                scope.advanceUntilIdle()
                read(harness.readingTime)
                val _ = model.open(second.id)
                scope.advanceUntilIdle()
                model.chapter.value?.chapterId shouldBe first.id
                model.saveHistory()
                scope.advanceUntilIdle()
                harness.historyOf(novel) shouldBe listOf(first.id)
                harness.clearHistory() shouldBe true
                gate.complete(Unit)
                scope.advanceUntilIdle()
                model.chapter.value?.chapterId shouldBe second.id
                harness.historyOf(novel)
            }

        override suspend fun loggedAroundClear(
            scope: TestScope,
            logged: List<Long>,
            firstLogged: CompletableDeferred<Unit>,
        ) = NovelReaderViewModelHarness.create(scope.testScheduler).use { harness ->
            val novel = harness.novel(harness.source("src"))
            val model = harness.open(novel, harness.chapter(novel, 1.0).id)
            scope.advanceUntilIdle()
            read(harness.readingTime)
            model.saveHistory()
            scope.advanceUntilIdle()
            val cleared = scope.async { harness.clearHistory() }
            scope.advanceUntilIdle()
            model.restartReadTimer()
            read(harness.readingTime)
            model.saveHistory()
            scope.advanceUntilIdle()
            firstLogged.complete(Unit)
            cleared.await() shouldBe true
            scope.advanceUntilIdle()
            logged.toList()
        }

        override suspend fun timeReadInLeftChapter(scope: TestScope, pick: Boolean): Long? =
            NovelReaderViewModelHarness.create(scope.testScheduler).use { harness ->
                val source = harness.source("src")
                val novel = harness.novel(source)
                val first = harness.chapter(novel, 1.0)
                val second = harness.chapter(novel, 2.0)
                val model = harness.open(novel, first.id)
                scope.advanceUntilIdle()
                read(harness.readingTime)

                val _ = if (pick) model.open(second.id) else model.nextChapter()
                scope.advanceUntilIdle()

                harness.readTimeOf(novel, first)
            }
    }
}
