package reikai.util

import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

class CollectEachTest {

    @Test
    fun `a value that fails costs none after it`() = runTest {
        val handled = mutableListOf<Int>()

        flowOf(1, 2, 3).collectEach("a number") {
            check(it != 2) { "failed" }
            handled += it
        }

        handled shouldBe listOf(1, 3)
    }

    @Test
    fun `a cancellation ends the collecting`() = runTest {
        val handled = mutableListOf<Int>()

        launch {
            flowOf(1, 2).collectEach("a number") {
                handled += it
                throw CancellationException()
            }
        }.join()

        handled shouldBe listOf(1)
    }
}
