package reikai.util

import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeSameInstanceAs
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.io.File

class MockIoDispatcherTest {

    private interface Suspending {
        suspend fun answer(): Int
    }

    @AfterEach
    fun tearDown() = resetVirtualDispatchers()

    @Test
    fun `a swap holds through a stubbed suspend call and ends with the real pair`() {
        val io = Dispatchers.IO
        val default = Dispatchers.Default

        val swapped = virtualDispatchers()
        val _ = mockk<Suspending> { coEvery { answer() } returns 1 }

        Dispatchers.IO shouldBeSameInstanceAs swapped
        Dispatchers.Default shouldBeSameInstanceAs swapped
        resetVirtualDispatchers()
        Dispatchers.IO shouldBeSameInstanceAs io
        Dispatchers.Default shouldBeSameInstanceAs default
    }

    // Work another test left running reads a getter between mockkStatic and its stubs, and mockk throws there
    @Test
    fun `no test mocks Dispatchers through mockk`() {
        val mocking = Regex("""mockkStatic\([^)]*Dispatchers|mockkObject\([^)]*Dispatchers""")

        File("src/test").walkTopDown().filter { it.extension == "kt" && it.name != "MockIoDispatcherTest.kt" }
            .filter { mocking.containsMatchIn(it.readText()) }.map { it.path }.toList() shouldBe emptyList()
    }
}
