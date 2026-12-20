package reikai.translate.page

import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource

/** The phone's models shared between reads and draws, reads first. */
class PhoneLockTest {

    private val phone = PhoneLock()
    private val shares = HeapShares(100)

    internal enum class Read {
        // A read that has already had its step
        DONE {
            override fun of(phone: PhoneLock) = phone.due().also { it.done() }
        },
        DUE {
            override fun of(phone: PhoneLock) = phone.due()
        }, ;

        abstract fun of(phone: PhoneLock): PhoneLock.Due
    }

    @ParameterizedTest(name = "a read {0}: the draw starts before it is done {1}")
    @CsvSource("DONE, true", "DUE, false")
    internal fun `a draw waits for a read that is due to ask for the phone`(
        read: Read,
        startsAtOnce: Boolean,
    ) = runTest {
        val reading = read.of(phone)
        var drawn = false
        launch { phone.draw(shares, 10) { drawn = true } }
        runCurrent()

        val drawnBeside = drawn
        reading.done()
        runCurrent()

        drawnBeside shouldBe startsAtOnce
        drawn shouldBe true
    }

    @Test
    fun `a draw waits for reads before it takes its heap, so a read due takes that heap and its step first`() =
        runTest {
            val order = mutableListOf<String>()
            val due = phone.due()
            launch { phone.draw(shares, 100) { order += "draw" } }
            runCurrent()
            launch {
                shares.taking(100) {
                    phone.step { order += "read" }
                    due.done()
                }
            }
            runCurrent()

            order shouldBe listOf("read", "draw")
        }

    @Test
    fun `a draw hands the phone to a read waiting for it between its models`() = runTest {
        val order = mutableListOf<String>()
        val queued = CompletableDeferred<Unit>()
        launch {
            phone.draw(shares, 10) { held ->
                order += "erase"
                queued.await()
                held.handOver()
                order += "lama"
            }
        }
        runCurrent()
        launch { phone.step { order += "read" } }
        runCurrent()
        queued.complete(Unit)
        runCurrent()

        order shouldBe listOf("erase", "read", "lama")
    }

    @Test
    fun `a read takes the phone while a draw's request is out, and the draw letters once it is back`() = runTest {
        val order = mutableListOf<String>()
        val answered = CompletableDeferred<Unit>()
        launch {
            phone.draw(shares, 10) { held ->
                held.away {
                    order += "asked"
                    answered.await()
                }
                order += "lettered"
            }
        }
        runCurrent()
        launch { phone.step { order += "read" } }
        runCurrent()
        answered.complete(Unit)
        runCurrent()

        order shouldBe listOf("asked", "read", "lettered")
    }
}
