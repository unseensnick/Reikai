package reikai.data.extension

import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow

/** An Update all run with nothing in it, for a test of a screen that only reads one. */
fun idleUpdateRun(): ExtensionUpdateRun = mockk(relaxUnitFun = true) {
    every { steps } returns MutableStateFlow(emptyMap())
    every { progress } returns MutableStateFlow(null)
}
