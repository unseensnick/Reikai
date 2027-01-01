package reikai.domain.recommendation

import eu.kanade.tachiyomi.source.CatalogueSource
import eu.kanade.tachiyomi.source.model.SManga
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import java.io.IOException
import kotlin.time.Duration.Companion.seconds

/** The carousel's loading ends by the one cap every recommendation call has, whatever the source does. */
class RelatedMangasLoaderTest {

    private fun manga(title: String) = SManga.create().apply {
        url = "/$title"
        this.title = title
    }

    private fun source() = mockk<CatalogueSource> {
        every { id } returns 1L
        every { name } returns "Source"
    }

    private val loader = RelatedMangasLoader(
        fetcher = mockk(relaxed = true),
        tasteCandidateFetcher = mockk(relaxed = true),
        trackerManager = mockk(relaxed = true),
        preferences = mockk { every { includeTrackerRecommendations.get() } returns false },
        providers = mockk(relaxed = true),
    )

    /** A source hands its failures over and returns, as one with nothing to suggest does. */
    @Test
    fun `a source that only failed is asked again, one with no suggestions is not`() = runTest {
        val failing = source().apply {
            coEvery { getRelatedMangaList(any(), any(), any()) } coAnswers {
                secondArg<(Throwable) -> Unit>()(IOException("HTTP error 503"))
            }
        }
        val empty = source().apply { coEvery { getRelatedMangaList(any(), any(), any()) } returns Unit }

        listOf(failing, empty).map { loader.load(manga("Mine"), it, emptyList(), emptyList()) {}.isCutShort } shouldBe
            listOf(true, false)
    }

    @Test
    fun `a source that never answers keeps what it pushed and lets the loading end`() = runTest {
        val source = source().apply {
            coEvery { getRelatedMangaList(any(), any(), any()) } coAnswers {
                thirdArg<
                    suspend (
                        Pair<String, List<SManga>>,
                        Boolean,
                    ) -> Unit,
                    >()("keyword" to listOf(manga("Found")), false)
                awaitCancellation()
            }
        }
        val pool = loader.load(manga("Mine"), source, emptyList(), emptyList()) {}

        pool.candidates.map { it.manga.title } shouldBe listOf("Found")
        pool.isCutShort shouldBe true
        (currentTime <= 15.seconds.inWholeMilliseconds) shouldBe true
    }
}
