package reikai.novel.source

import eu.kanade.tachiyomi.network.HttpException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import reikai.domain.source.CatalogueEnd
import reikai.novel.host.LnPluginException
import reikai.novel.host.SourceNovel
import java.io.IOException

/** Which results a failed request inside the call stands in for, and which it leaves alone. */
class FetchFailuresTest {

    // A paged plugin leaves the chapters to parsePage, so a novel with pages and none listed yet was found.
    @Test
    fun `a paged novel with its chapters left to its pages is kept beside a failed request`() = runTest {
        val novel = SourceNovel(path = "n", name = "N", totalPages = 3)

        novelOrFailedFetch {
            currentCoroutineContext()[FetchFailures]!!.record(HttpException(404))
            novel
        } shouldBe novel
    }

    // Some sites answer 404 past their last page, which a plugin reads as a page listing nothing.
    @Test
    fun `a later page a site answers 404 for ends the listing`() = runTest {
        emptyListing(page = 2, HttpException(404)) shouldBe NothingListed
    }

    // A plugin's own status check throws over it instead, and the host names the failed request as the cause.
    @Test
    fun `a later page a source throws over a 404 for ends the listing`() = runTest {
        listingOrFailedFetch(page = 2) { throw LnPluginException("not ok", HttpException(404)) } shouldBe NothingListed
    }

    @Test
    fun `a first page a source throws over a 404 for is reported`() = runTest {
        shouldThrow<LnPluginException> {
            listingOrFailedFetch(page = 1) { throw LnPluginException("not ok", HttpException(404)) }
        }
    }

    @ParameterizedTest
    @MethodSource("reported")
    fun `an empty listing reports any other failed request`(page: Int, failure: Throwable) = runTest {
        shouldThrow<Throwable> { emptyListing(page, failure) } shouldBe failure
    }

    private suspend fun emptyListing(page: Int, failure: Throwable) = listingOrFailedFetch(page) {
        currentCoroutineContext()[FetchFailures]!!.record(failure)
        NothingListed
    }

    private companion object {
        val NothingListed = NovelItemsPage(emptyList(), CatalogueEnd.Inferred)

        @JvmStatic
        fun reported() = listOf(
            Arguments.of(1, HttpException(404)),
            Arguments.of(2, HttpException(403)),
            Arguments.of(2, HttpException(521)),
            Arguments.of(2, IOException("offline")),
        )
    }
}
