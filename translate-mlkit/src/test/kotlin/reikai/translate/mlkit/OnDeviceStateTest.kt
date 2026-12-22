package reikai.translate.mlkit

import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

/** What a store of models holds, over a store that is only a set the test writes to. */
@OptIn(ExperimentalCoroutinesApi::class)
class OnDeviceStateTest {

    private var store = setOf("en")
    private val state = OnDeviceState { store }

    enum class End { LANDED, FAILED, CANCELLED }

    // A cancelled or failed download may still have landed files, which a screen and the plan must see
    @ParameterizedTest(name = "{0}")
    @EnumSource(End::class)
    fun `a change is seen by whoever watches the store, however it ends`(end: End) = runTest {
        val seen = mutableListOf<Set<String>>()
        val watching = launch { state.changes.toList(seen) }
        runCurrent()
        val stopped = CompletableDeferred<Unit>()
        val change = launch {
            val _ = runCatching {
                state.changing {
                    store = store + "ko"
                    when (end) {
                        End.LANDED -> Unit
                        End.FAILED -> error("The download failed")
                        End.CANCELLED -> stopped.await()
                    }
                }
            }
        }
        runCurrent()

        // Ends the one still waiting; the others have ended already
        change.cancel()
        change.join()
        runCurrent()
        watching.cancel()

        seen shouldBe listOf(setOf("en"), setOf("en", "ko"))
    }

    // A landed download recorded as failed would wait out a cooldown, and a delete on the app scope would crash
    @Test
    fun `a read that fails after a change keeps the change's result and what was held`() = runTest {
        var readable = true
        val failing = OnDeviceState { if (readable) store else error("Unreadable") }
        val _ = failing.current()
        readable = false

        val result = failing.changing {
            store = store + "ko"
            "landed"
        }

        (result to failing.value) shouldBe ("landed" to setOf("en"))
    }

    @Test
    fun `a first read taken outside the state never replaces one a change made`() = runTest {
        state.changing { store = store + "ko" }

        state.seed(setOf("stale"))

        state.changes.first() shouldBe setOf("en", "ko")
    }
}
