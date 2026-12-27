package reikai.domain.merge

import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import reikai.domain.library.ContentType
import tachiyomi.core.common.preference.InMemoryPreferenceStore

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

    /** A mark made while another rebuild ran would be stored under the stamp from before it, and never read. */
    @Test
    fun `a rebuild stores the ranking as it stands when its turn comes`() = runTest {
        var ranking = "before"
        val stored = mutableListOf<String?>()
        val first = CompletableDeferred<Unit>()
        val repository = mockk<MergedChapterUnitRepository>(relaxed = true) {
            coEvery { isStale(any(), any()) } returns true
            coEvery { replaceGroup(any(), any(), any(), any()) } answers { stored += arg<String?>(3) }
        }
        val stitcher = mockk<MergedGroupStitcher> {
            coEvery { contentType } returns ContentType.MANGA
            every { hiddenChapters } returns InMemoryPreferenceStore().getStringSet("hidden", emptySet())
            coEvery { rankings() } answers { mapOf(1L to ranking) }
            coEvery { ranking(1L) } answers { ranking }
            coEvery { stitch(1L) } coAnswers {
                first.await()
                MergedChapterUnitRepository.GroupStitch(emptyList(), emptyMap())
            }
        }
        val reconcile = ReconcileMergedChapters(repository, setOf(stitcher))

        val held = launch { val _ = reconcile.currentStitch(ContentType.MANGA, 1L) }
        val queued = launch { val _ = reconcile.currentStitch(ContentType.MANGA, 1L) }
        runCurrent()
        ranking = "after"
        first.complete(Unit)
        joinAll(held, queued)

        stored.last() shouldBe "after"
    }

    /** Throws on group 1, the bad row. */
    private fun stitcher(type: ContentType) = mockk<MergedGroupStitcher> {
        coEvery { contentType } returns type
        every { hiddenChapters } returns InMemoryPreferenceStore().getStringSet("hidden", emptySet())
        coEvery { rankings() } returns emptyMap()
        coEvery { ranking(any()) } returns null
        coEvery { stitch(1L) } throws IllegalStateException("bad chapter row")
        coEvery { stitch(neq(1L)) } returns MergedChapterUnitRepository.GroupStitch(emptyList(), emptyMap())
    }
}
