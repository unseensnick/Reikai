package reikai.translate.page

import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource

/** The heap shared out in bytes between a draw and the reads beside it. */
class HeapSharesTest {

    @ParameterizedTest(name = "budget {0}, {1} held: {2} more goes in at once {3}")
    @CsvSource(
        "100, 60, 40, true",
        "100, 60, 41, false",
        // Larger than the whole budget: alone, once nothing else is held
        "100, 0, 150, true",
        "100, 10, 150, false",
        // A budget no larger than nothing bounds nothing
        "0, 50, 50, true",
    )
    fun `a share goes in at once only while it fits beside what is held`(
        budget: Long,
        held: Long,
        asked: Long,
        admitted: Boolean,
    ) = runTest {
        val shares = HeapShares(budget)
        val release = CompletableDeferred<Unit>()
        launch { shares.taking(held) { release.await() } }
        runCurrent()

        var entered = false
        val asking = launch { shares.taking(asked) { entered = true } }
        runCurrent()
        val enteredBeside = entered
        release.complete(Unit)
        asking.join()

        enteredBeside shouldBe admitted
        entered shouldBe true
    }

    @Test
    fun `a share waiting its turn is not passed by a smaller one asked after it`() = runTest {
        val shares = HeapShares(100)
        val release = CompletableDeferred<Unit>()
        launch { shares.taking(60) { release.await() } }
        runCurrent()
        val order = mutableListOf<String>()
        launch { shares.taking(80) { order += "large" } }
        runCurrent()
        launch { shares.taking(10) { order += "small" } }
        runCurrent()

        val beforeRelease = order.toList()
        release.complete(Unit)
        runCurrent()

        beforeRelease shouldBe emptyList()
        order shouldBe listOf("large", "small")
    }

    enum class Ending { RETURNS, THROWS, CANCELLED }

    @ParameterizedTest(name = "a holder that {0} hands its share back")
    @CsvSource("RETURNS", "THROWS", "CANCELLED")
    fun `a share is handed back however its holder ends`(ending: Ending) = runTest {
        val shares = HeapShares(100)
        val holder = launch {
            val _ = runCatching {
                shares.taking(100) {
                    when (ending) {
                        Ending.RETURNS -> Unit
                        Ending.THROWS -> error("page failed")
                        Ending.CANCELLED -> CompletableDeferred<Unit>().await()
                    }
                }
            }
        }
        runCurrent()
        // Ends only the holder still waiting
        holder.cancel()
        runCurrent()

        var entered = false
        launch { shares.taking(100) { entered = true } }
        runCurrent()

        entered shouldBe true
    }
}
