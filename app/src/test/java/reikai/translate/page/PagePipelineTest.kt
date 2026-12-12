package reikai.translate.page

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.mockk.mockk
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import reikai.translate.page.image.Raster
import reikai.translate.page.model.PageModel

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
        val results = pipeline.read({ _ -> reader }, 3, { Raster(it, 1, IntArray(it)) }) { ends }

        reader.read shouldBe read.split('|').map(String::toInt)
        results.indices.filter { results[it].isFailure } shouldBe failed.split('|').map(String::toInt)
    }

    @Test
    fun `a tall strip is read as overlapping tiles, each region kept once`() = runTest {
        val heights = mutableListOf<Int>()
        // Each tile read finds one region at its middle
        val reader = object : PageReading {
            override suspend fun read(page: Raster): PageRead {
                heights += page.height
                val region = PageRegion(PageBox(0f, 0.45f, 1f, 0.55f), "原文", "", null)
                return PageRead(listOf(region), BooleanArray(page.width * page.height))
            }
        }
        val pipeline = PagePipeline({ mockk() }, mockk(), raw = true, Mutex())

        val read = pipeline.read({ _ -> reader }, 1, { Raster(100, 500, IntArray(100 * 500)) }) { false }
            .single().getOrThrow()

        heights shouldBe listOf(175, 200, 225)
        read.regions.size shouldBe 3
        read.core.size shouldBe 100 * 500
    }

    private class Session : AutoCloseable {
        var closed = false

        override fun close() {
            closed = true
        }
    }

    @Test
    fun `an Error while a reader opens its models closes the sessions it already opened`() = runTest {
        val detector = Session()

        val _ = shouldThrow<OutOfMemoryError> {
            PagePipeline.sessions({ if (it == PageModel.TEXT_DETECTOR) detector else throw OutOfMemoryError() }) {
                it(PageModel.TEXT_DETECTOR)
                it(PageModel.MANGA_OCR_ENCODER)
            }
        }

        detector.closed shouldBe true
    }
}
