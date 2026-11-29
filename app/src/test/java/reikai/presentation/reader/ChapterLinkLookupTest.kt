package reikai.presentation.reader

import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ChapterLinkLookupTest {
    @Test
    fun `a stalled lookup releases its caller for the browser fallback`() = runTest {
        val lookup = CompletableDeferred<Long?>()
        val result = async { lookup.awaitChapterLink() }

        advanceTimeBy(1_500)
        runCurrent()

        result.isCompleted shouldBe true
        result.await() shouldBe null
    }

    @Test
    fun `a completed lookup returns the resolved entry`() = runTest {
        val lookup = CompletableDeferred<Long?>(42L)

        lookup.awaitChapterLink() shouldBe 42L
    }
}
