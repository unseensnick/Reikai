package reikai.domain.manga

import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import reikai.domain.library.ReikaiLibraryPreferences
import reikai.presentation.recents.EmittingPreferenceStore
import tachiyomi.domain.track.interactor.GetTracks
import tachiyomi.domain.track.model.Track

class GetTracksInGroupTest {

    private val preferences = ReikaiLibraryPreferences(EmittingPreferenceStore())
    private val getTracks = mockk<GetTracks>()
    private val mergeManager = mockk<MangaMergeManager> {
        every { relatedIdsChanges() } returns flowOf(Unit)
    }
    private val interactor = GetTracksInGroup(preferences, getTracks, mergeManager, ::servedBy)

    /** The server tracks the second and third entries' sources; the first is a web source. */
    private fun servedBy(track: Track) = if (track.trackerId == SERVER) track.mangaId != 1L else null

    private fun track(mangaId: Long, trackerId: Long, lastChapterRead: Double = 0.0) = Track(
        id = -1L,
        mangaId = mangaId,
        trackerId = trackerId,
        remoteId = 100L,
        libraryId = null,
        title = "title",
        lastChapterRead = lastChapterRead,
        totalChapters = 0L,
        status = 0L,
        score = 0.0,
        remoteUrl = "",
        startDate = null,
        finishDate = null,
        private = false,
    )

    private fun group(vararg ids: Long) {
        coEvery { mergeManager.relatedIdsList(any()) } returns ids.toList()
    }

    @Test
    fun `unions the tracks of every group member`() = runTest {
        group(1L, 2L)
        coEvery { getTracks.await(1L) } returns listOf(track(1L, trackerId = 10L))
        coEvery { getTracks.await(2L) } returns listOf(track(2L, trackerId = 20L))

        interactor.await(1L).map { it.trackerId } shouldContainExactlyInAnyOrder listOf(10L, 20L)
    }

    // Each server counts its own source, so the one read less is still told, and refreshed, by its own row
    @Test
    fun `two sources of one server keep a row each where a shared tracker keeps its furthest`() = runTest {
        group(2L, 3L)
        coEvery { getTracks.await(2L) } returns listOf(track(2L, SERVER, 50.0), track(2L, trackerId = 10L, 50.0))
        coEvery { getTracks.await(3L) } returns listOf(track(3L, SERVER, 5.0), track(3L, trackerId = 10L, 5.0))

        interactor.await(2L).map { it.mangaId to it.trackerId } shouldContainExactlyInAnyOrder
            listOf(2L to 10L, 2L to SERVER, 3L to SERVER)
    }

    // Copied there by an earlier version's split; a push of it would send the server another source's numbers
    @Test
    fun `a server's row on a source it does not serve is never one to push`() = runTest {
        group(1L)
        coEvery { getTracks.await(1L) } returns listOf(track(1L, SERVER), track(1L, trackerId = 10L))

        interactor.await(1L).map { it.trackerId } shouldContainExactly listOf(10L)
    }

    @Test
    fun `a split hands out the shared trackers and leaves a server's on its source`() = runTest {
        val written = mutableListOf<Track>()
        coEvery { getTracks.await(1L) } returns emptyList()
        coEvery { getTracks.await(2L) } returns listOf(track(2L, SERVER, 5.0), track(2L, trackerId = 10L, 5.0))
        PropagateTrackerLinks(
            preferences,
            mockk { coEvery { await(any()) } returns mockk { every { favorite } returns true } },
            getTracks,
            mockk { coEvery { awaitAll(any()) } answers { written += firstArg<List<Track>>() } },
            ::servedBy,
        ).distribute(listOf(1L, 2L))

        written.map { it.mangaId to it.trackerId } shouldContainExactly listOf(1L to 10L)
    }

    @Test
    fun `an ungrouped manga reads its own tracks`() = runTest {
        group(7L)
        coEvery { getTracks.await(7L) } returns listOf(track(7L, trackerId = 10L))

        interactor.await(7L).map { it.mangaId } shouldContainExactly listOf(7L)
    }

    private companion object {
        const val SERVER = 6L
    }
}
