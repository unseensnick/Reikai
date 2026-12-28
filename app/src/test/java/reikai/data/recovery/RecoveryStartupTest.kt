package reikai.data.recovery

import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.RegisterExtension
import reikai.data.recovery.RecoveryStartup.State
import reikai.presentation.MainDispatcherExtension

@OptIn(ExperimentalCoroutinesApi::class)
class RecoveryStartupTest {
    @JvmField
    @RegisterExtension
    val main = MainDispatcherExtension()

    @Test
    fun `a normal launch is ready synchronously without opening the upgrade path`() = runTest {
        var started = false
        val session = RecoveryStartup.Session(this, { error("Unexpected database upgrade") }) { started = true }

        session.start(check = false)

        started shouldBe true
        session.state.value shouldBe State.Ready
    }

    @Test
    fun `workers and replay stay behind a decision and repeated retries cannot start the app twice`() = runTest {
        val first = CompletableDeferred<RecoveryIssue?>()
        val second = CompletableDeferred<RecoveryIssue?>()
        val attempts = ArrayDeque(listOf(first, second))
        val statesAtStart = mutableListOf<State>()
        lateinit var session: RecoveryStartup.Session
        session = RecoveryStartup.Session(this, { attempts.removeFirst().await() }) {
            statesAtStart += session.state.value
        }

        session.start(check = true)
        runCurrent()
        session.state.value shouldBe State.Preparing
        val _ = first.complete(RecoveryIssue.Failure)
        advanceUntilIdle()
        session.state.value shouldBe State.Blocked(RecoveryIssue.Failure)
        session.requiredDecision shouldBe true
        statesAtStart shouldBe emptyList()

        session.retry()
        session.retry()
        runCurrent()
        session.state.value shouldBe State.Preparing
        val _ = second.complete(null)
        advanceUntilIdle()
        session.retry()
        advanceUntilIdle()

        statesAtStart shouldBe listOf(State.Preparing)
        session.state.value shouldBe State.Ready
    }

    @Test
    fun `a failed file read leaves the foreground able to retry without launching deferred work`() = runTest {
        val session = RecoveryStartup.Session(this, { throw java.io.IOException() }) { error("Replayed early") }

        session.start(check = true)
        advanceUntilIdle()

        session.state.value shouldBe State.Blocked(RecoveryIssue.Failure)
    }
}
