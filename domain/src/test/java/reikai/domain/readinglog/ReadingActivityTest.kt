package reikai.domain.readinglog

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

class ReadingActivityTest {

    @Test
    fun `a clear cannot slip between history and its session or leave a stale write behind`() = runTest {
        val activity = ReadingActivity()
        val pending = activity.current
        val rows = mutableListOf<String>()
        val release = CompletableDeferred<Unit>()
        val writing = launch(start = CoroutineStart.UNDISPATCHED) {
            pending.write {
                rows += "history"
                release.await()
                rows += "session"
            }
        }

        val clearing = launch(start = CoroutineStart.UNDISPATCHED) { activity.clear { rows.clear() } }
        val _ = release.complete(Unit)
        writing.join()
        clearing.join()
        pending.write { rows += "listening" }
        activity.current.write { rows += "later" }

        rows shouldBe listOf("later")
    }

    @Test
    fun `a rolled back clear keeps previously queued activity`() = runTest {
        val activity = ReadingActivity()
        val pending = activity.current
        val rows = mutableListOf<String>()

        shouldThrow<IllegalStateException> { activity.clear { error("rollback") } }
        pending.write { rows += "history" }

        rows shouldBe listOf("history")
    }
}
