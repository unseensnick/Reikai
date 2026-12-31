package reikai.util

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test

class RunCatchingCancellableTest {

    @Test
    fun `a cancellation is rethrown rather than reported`() = runTest {
        shouldThrow<CancellationException> { runCatchingCancellable { throw CancellationException("gone") } }
    }

    @Test
    fun `a source's own timeout is reported, as nobody cancelled the caller`() = runTest {
        val result = runCatchingCancellable { withTimeout(1) { awaitCancellation() } }

        result.exceptionOrNull().shouldBeInstanceOf<TimeoutCancellationException>()
    }

    @Test
    fun `a timeout around the caller still ends it`() = runTest {
        var reported = false

        shouldThrow<TimeoutCancellationException> {
            withTimeout(1) {
                val _ = runCatchingCancellable { awaitCancellation() }
                reported = true
            }
        }

        reported shouldBe false
    }

    /** What the sites it replaced did not do: they caught Exception, so an Error left their scope. */
    @Test
    fun `an Error is reported as a failure like any other throwable`() = runTest {
        val error = NoSuchMethodError("stale extension")

        runCatchingCancellable { throw error }.exceptionOrNull() shouldBe error
    }

    @Test
    fun `a value is reported as a success`() = runTest {
        runCatchingCancellable { 1 }.getOrNull() shouldBe 1
    }
}
