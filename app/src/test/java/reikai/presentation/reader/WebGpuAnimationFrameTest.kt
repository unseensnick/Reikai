package reikai.presentation.reader

import ca.mpreg.webgpuviewer.viewer.AnimationFrame
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import java.nio.ByteBuffer

class WebGpuAnimationFrameTest {

    @Test
    fun `cancellation during decode releases the undelivered frame`() = runTest {
        var closed = 0
        val worker = StandardTestDispatcher(testScheduler)

        val player = launch {
            decodeAnimationFrame(
                worker,
                decode = {
                    cancel()
                    AutoCloseable { closed++ }
                },
            ) { AnimationFrame(ByteBuffer.allocate(4), 100) { it.close() } }
        }
        player.join()

        player.isCancelled shouldBe true
        closed shouldBe 1
    }

    @Test
    fun `the player takes ownership of a delivered frame`() = runTest {
        var closed = 0

        val frame = decodeAnimationFrame(
            StandardTestDispatcher(testScheduler),
            decode = { AutoCloseable { closed++ } },
        ) { AnimationFrame(ByteBuffer.allocate(4), 100) { it.close() } }

        closed shouldBe 0
        checkNotNull(frame).close()
        closed shouldBe 1
    }
}
