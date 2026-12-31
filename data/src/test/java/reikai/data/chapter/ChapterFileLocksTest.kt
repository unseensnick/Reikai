package reikai.data.chapter

import io.kotest.matchers.shouldBe
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ChapterFileLocksTest {
    @Test
    fun `a slow transfer protects both paths while another title can open`() = runTest {
        val locks = ChapterFileLocks()
        val writing = async {
            locks.withPaths("Site/Book/old", "Site/Book/new") { delay(60_000) }
        }
        runCurrent()
        val same = async { locks.withPaths("Site/BOOK/new/page", null) { Unit } }
        val other = async { locks.withPaths("Site/Other/new", null) { Unit } }
        runCurrent()

        same.isCompleted shouldBe false
        other.isCompleted shouldBe true
        writing.await()
        same.await()
    }

    @Test
    fun `a transfer across titles cannot start while the destination is being read`() = runTest {
        val locks = ChapterFileLocks()
        val reading = async { locks.withPaths("Site/Other/target", null) { delay(60_000) } }
        runCurrent()
        val transfer = async { locks.withPaths("Site/Book/old", "Site/Other/target") { Unit } }
        runCurrent()

        transfer.isCompleted shouldBe false
        reading.await()
        transfer.await()
    }
}
