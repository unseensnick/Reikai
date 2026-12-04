package reikai.data.extension

import eu.kanade.tachiyomi.extension.model.InstallStep
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.jupiter.api.Test
import reikai.data.task.AppTask
import reikai.data.task.AppTaskProgress
import reikai.data.task.TaskCount
import reikai.domain.source.SourceKey
import kotlin.time.Duration.Companion.seconds

class ExtensionUpdateRunTest {

    private val started = mutableListOf<String>()
    private val cancelled = mutableListOf<String>()
    private val tasks = AppTaskProgress()

    // Library series per manga source: source n holds n series.
    private fun TestScope.run() =
        ExtensionUpdateRun(this, tasks, { (1L..9L).associate { SourceKey.Manga(it) to it } }, testScheduler.timeSource)

    private fun task(
        key: String,
        source: Long = 0,
        gate: CompletableDeferred<Unit>? = null,
        took: Long = 0,
        fails: Boolean = false,
    ) = ExtensionUpdateTask(
        key = key,
        sources = setOf(SourceKey.Manga(source)),
        install = { onStep ->
            started += key
            onStep(InstallStep.Downloading)
            gate?.await()
            delay(took)
            // An Error, not an Exception: the plugin host can throw one, and it must fail only this update.
            if (fails) throw StackOverflowError("broken $key")
            InstallStep.Installed
        },
        cancel = { cancelled += key },
    )

    @Test
    fun `the most used extensions start first`() = runTest {
        run().start(listOf(task("c", 1), task("a", 9), task("d", 0), task("b", 5)))
        advanceUntilIdle()

        started shouldContainExactly listOf("a", "b", "c", "d")
    }

    @Test
    fun `no more than a few update at once`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val run = run()

        run.start((1..6).map { task("e$it", gate = gate) })
        runCurrent()

        started.size shouldBe ExtensionUpdateRun.MAX_AT_ONCE
        gate.complete(Unit)
        advanceUntilIdle()
    }

    @Test
    fun `a failed update keeps its error and the rest still update`() = runTest {
        val run = run()

        run.start(listOf(task("ok1", 3), task("bad", 2, fails = true), task("ok2", 1)))
        advanceUntilIdle()

        started shouldContainExactly listOf("ok1", "bad", "ok2")
        run.steps.value.keys shouldBe setOf("bad")
        (run.steps.value["bad"] is InstallStep.Error) shouldBe true
        run.progress.value shouldBe null
    }

    @Test
    fun `cancel all stops every unfinished update and starts no more`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val run = run()
        run.start((1..5).map { task("e$it", source = it.toLong(), gate = gate) })
        runCurrent()

        run.cancelAll()
        advanceUntilIdle()

        started shouldContainExactly listOf("e5", "e4", "e3")
        // Only the three that started have anything outside their coroutine to cancel.
        cancelled.sorted() shouldContainExactly listOf("e3", "e4", "e5")
        run.steps.value.keys.shouldBeEmpty()
        run.progress.value shouldBe null
    }

    @Test
    fun `an Update all right after cancelling one before it began still runs to the end`() = runTest {
        val run = run()
        run.start(listOf(task("a"), task("b")))
        run.cancelAll()

        run.start(listOf(task("c")))
        advanceUntilIdle()

        started shouldContainExactly listOf("c")
        run.progress.value shouldBe null
        tasks.running.value.keys.shouldBeEmpty()
    }

    @Test
    fun `restarting twice waits for the first update to finish cancelling`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val run = run()
        val first = ExtensionUpdateTask(
            key = "a",
            sources = emptySet(),
            install = {
                try {
                    awaitCancellation()
                } finally {
                    withContext(NonCancellable) { gate.await() }
                }
            },
            cancel = { cancelled += "a" },
        )
        run.start(listOf(first))
        runCurrent()
        run.cancelAll()
        run.start(listOf(task("a")))
        runCurrent()
        run.cancelAll()
        run.start(listOf(task("a")))
        runCurrent()
        val startedDuringCleanup = started.toList()
        gate.complete(Unit)
        advanceUntilIdle()

        startedDuringCleanup.shouldBeEmpty()
        cancelled shouldContainExactly listOf("a")
        started shouldContainExactly listOf("a")
        run.progress.value shouldBe null
    }

    @Test
    fun `an Update all after cancelling one whose updates were about to start still runs to the end`() = runTest {
        val run = run()
        // Cancels while b and c are launched but not yet running, so their own code never gives back their slots.
        val cancelling = ExtensionUpdateTask("a", setOf(SourceKey.Manga(9)), install = {
            run.cancelAll()
            InstallStep.Installed
        })
        run.start(listOf(cancelling, task("b", 5), task("c", 1)))
        runCurrent()

        run.start(listOf(task("d")))
        advanceUntilIdle()

        started shouldContainExactly listOf("d")
        run.progress.value shouldBe null
    }

    @Test
    fun `a run cancelled before it suspends leaves the next Update all's updates to that run`() = runTest {
        lateinit var run: ExtensionUpdateRun
        var counted = false
        // The first run is cancelled and replaced while it reads the counts, and carries on without suspending
        // into the loop that picks the next update.
        run = ExtensionUpdateRun(
            this,
            tasks,
            {
                if (!counted) {
                    counted = true
                    run.cancelAll()
                    run.start(listOf(task("c")))
                }
                emptyMap()
            },
            testScheduler.timeSource,
        )
        run.start(listOf(task("a")))

        advanceUntilIdle()

        started shouldContainExactly listOf("c")
    }

    @Test
    fun `a single install clears the extension's error from an earlier run`() = runTest {
        val run = run()
        run.start(listOf(task("bad", fails = true)))
        advanceUntilIdle()

        run.clearError("bad")

        run.steps.value.keys.shouldBeEmpty()
    }

    @Test
    fun `the time left is estimated from the updates that finished`() = runTest {
        val run = run()
        // Three at a time, 9 s each: the first three finish together at 9 s, with three of six left.
        run.start((1..6).map { task("e$it", source = 7L - it, took = 9_000) })

        testScheduler.advanceTimeBy(9_001)
        runCurrent()

        run.progress.value shouldBe ExtensionUpdateProgress(finished = 3, failed = 0, total = 6, remaining = 9.seconds)
        advanceUntilIdle()
    }

    @Test
    fun `an Update all during a run adds only the updates not already in it`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val run = run()
        run.start(listOf(task("a", gate = gate)))
        runCurrent()

        run.start(listOf(task("a", gate = gate), task("b", gate = gate)))
        runCurrent()

        run.progress.value?.total shouldBe 2
        started shouldContainExactly listOf("a", "b")
        gate.complete(Unit)
        advanceUntilIdle()
    }

    @Test
    fun `the banner counts the run while it lasts and drops it after`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val run = run()
        run.start(listOf(task("a", gate = gate), task("b", gate = gate)))
        runCurrent()

        tasks.running.value[AppTask.EXTENSION_UPDATE] shouldBe TaskCount(0, 2)
        gate.complete(Unit)
        advanceUntilIdle()
        tasks.running.value.keys.shouldBeEmpty()
    }
}
