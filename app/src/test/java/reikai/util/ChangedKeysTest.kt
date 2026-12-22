package reikai.util

import io.kotest.matchers.shouldBe
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

class ChangedKeysTest {

    // Written without the collector running between, so it sees only the last map
    @Test
    fun `a collector that fell behind gets every key added, changed or removed since the map it last saw`() = runTest {
        val state = MutableStateFlow(mapOf("kept" to 1, "changed" to 1, "removed" to 1))
        val changed = mutableListOf<String>()
        backgroundScope.launch { state.changedKeys().collect { changed += it } }
        runCurrent()

        state.value = state.value + ("changed" to 2)
        state.value = state.value - "removed" + ("added" to 1)
        runCurrent()

        changed.toSet() shouldBe setOf("changed", "removed", "added")
    }
}
