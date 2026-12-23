package reikai.translate.mlkit

import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

/** ML Kit's shared translators, over handles that only record when they are closed. */
@OptIn(ExperimentalCoroutinesApi::class)
class SharedHandlesTest {

    private val closed = mutableListOf<String>()
    private var opened = 0

    private fun handles(scope: CoroutineScope) =
        SharedHandles<String, String>(scope, IDLE, open = { "$it#${++opened}" }, close = { closed += it })

    @Test
    fun `a use that fails still lets its handle close once idle, and the next use opens another`() = runTest {
        val handles = handles(this)

        val _ = runCatching { handles.using("ja-en") { error("The model failed") } }
        advanceTimeBy(IDLE + 1)

        closed shouldBe listOf("ja-en#1")
        handles.using("ja-en") { it } shouldBe "ja-en#2"
    }

    /** Delete model drops its pairs, whose files a translator left open would hold. */
    @Test
    fun `an idle handle that is dropped closes at once and only once, the others left open`() = runTest {
        val handles = handles(this)
        handles.using("ja-en") {}
        handles.using("ko-en") {}

        handles.drop { it == "ja-en" }
        val atOnce = closed.toList()
        advanceTimeBy(IDLE + 1)

        atOnce shouldBe listOf("ja-en#1")
        closed shouldBe listOf("ja-en#1", "ko-en#2")
    }

    @Test
    fun `a handle another caller still uses is not closed for idling`() = runTest {
        val handles = handles(this)
        val long = launch { handles.using("ja-en") { delay(IDLE * 3) } }
        runCurrent()

        handles.using("ja-en") {}
        advanceTimeBy(IDLE * 2)
        val whileUsed = closed.toList()
        long.join()
        advanceTimeBy(IDLE + 1)

        whileUsed shouldBe emptyList()
        closed shouldBe listOf("ja-en#1")
    }

    @Test
    fun `a handle dropped while in use closes once its last user lets go`() = runTest {
        val handles = handles(this)
        val long = launch { handles.using("ja-en") { delay(IDLE) } }
        runCurrent()

        handles.using("ja-en") { handles.drop { true } }
        val whileUsed = closed.toList()
        long.join()

        whileUsed shouldBe emptyList()
        closed shouldBe listOf("ja-en#1")
    }

    private companion object {
        const val IDLE = 60_000L
    }
}
