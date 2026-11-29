package reikai.domain.merge

import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import reikai.domain.library.ContentType

class ReconcileMergedChaptersTest {

    @Test
    fun `a group whose stitch throws holds up neither its type nor the other type`() = runTest {
        val rebuilt = mutableListOf<Long>()
        val repository = mockk<MergedChapterUnitRepository>(relaxed = true) {
            coEvery { getRankings() } returns emptyMap()
            coEvery { claimPendingGroups(ContentType.MANGA) } returns listOf(1L, 2L)
            coEvery { claimPendingGroups(ContentType.NOVELS) } returns listOf(3L)
            coEvery { isStale(any(), any()) } returns true
            coEvery { replaceGroup(any(), any(), any(), any()) } answers { rebuilt += secondArg<Long>() }
        }

        ReconcileMergedChapters(repository, linkedSetOf(stitcher(ContentType.MANGA), stitcher(ContentType.NOVELS)))
            .await()

        rebuilt shouldBe listOf(2L, 3L)
    }

    @Test
    fun `a group whose stitch throws keeps its claim for the next reconcile`() = runTest {
        val released = mutableListOf<Long>()
        val repository = mockk<MergedChapterUnitRepository>(relaxed = true) {
            coEvery { claimPendingGroups(ContentType.MANGA) } returns listOf(1L, 2L)
            coEvery { claimPendingGroups(ContentType.NOVELS) } returns emptyList()
            coEvery { isStale(any(), any()) } returns true
            coEvery { releaseClaim(any()) } answers { released += firstArg<Long>() }
        }

        ReconcileMergedChapters(repository, linkedSetOf(stitcher(ContentType.MANGA), stitcher(ContentType.NOVELS)))
            .await()

        released shouldBe listOf(2L)
    }

    @Test
    fun `a reconcile for one type leaves the other type's groups pending`() = runTest {
        val rebuilt = mutableListOf<Long>()
        val repository = mockk<MergedChapterUnitRepository>(relaxed = true) {
            coEvery { getRankings() } returns emptyMap()
            coEvery { claimPendingGroups(ContentType.MANGA) } returns listOf(2L)
            coEvery { claimPendingGroups(ContentType.NOVELS) } returns listOf(3L)
            coEvery { isStale(any(), any()) } returns true
            coEvery { replaceGroup(any(), any(), any(), any()) } answers { rebuilt += secondArg<Long>() }
        }

        ReconcileMergedChapters(repository, linkedSetOf(stitcher(ContentType.MANGA), stitcher(ContentType.NOVELS)))
            .await(ContentType.NOVELS)

        rebuilt shouldBe listOf(3L)
    }

    /** Throws on group 1, the bad row. */
    private fun stitcher(type: ContentType) = mockk<MergedGroupStitcher> {
        coEvery { contentType } returns type
        coEvery { rankings() } returns emptyMap()
        coEvery { stitch(1L) } throws IllegalStateException("bad chapter row")
        coEvery { stitch(neq(1L)) } returns MergedChapterUnitRepository.GroupStitch(emptyList(), emptyMap())
    }
}
