package reikai.translate.page

import io.kotest.matchers.shouldBe
import io.mockk.mockk
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import reikai.translate.page.image.Raster

/** A batch of pages read by one reader, each page's failure its own. */
class PagePipelineTest {

    private class Reader(private val failing: Int) : PageReading {
        val read = mutableListOf<Int>()

        override suspend fun read(page: Raster): PageRead {
            val index = page.width
            read += index
            if (index == failing) error("page $index failed")
            return PageRead(emptyList(), BooleanArray(0))
        }

        override fun close() = Unit
    }

    @ParameterizedTest(name = "the failure ends the batch {0}: read {1}, failed {2}")
    @CsvSource("false, 0|1|2, 1", "true, 0|1, 1|2")
    fun `a page whose read fails is its own, unless its failure ends the batch`(
        ends: Boolean,
        read: String,
        failed: String,
    ) = runTest {
        val reader = Reader(failing = 1)
        val pipeline = PagePipeline({ mockk() }, mockk(), raw = true, Mutex())

        // Each page's index is its width, so the reader can tell them apart
        val results = pipeline.read({ reader }, 3, { Raster(it, 1, IntArray(it)) }) { ends }

        reader.read shouldBe read.split('|').map(String::toInt)
        results.indices.filter { results[it].isFailure } shouldBe failed.split('|').map(String::toInt)
    }
}
