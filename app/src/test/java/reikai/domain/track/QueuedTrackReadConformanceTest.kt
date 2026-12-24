package reikai.domain.track

import io.kotest.assertions.throwables.shouldThrow
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import reikai.domain.novel.NovelTrackRepository
import reikai.domain.novel.interactor.GetNovelTracks
import tachiyomi.domain.track.interactor.GetTracks
import tachiyomi.domain.track.repository.TrackRepository

/** The delayed drain takes a null row for an unbound tracker, so a failed read must never answer null. */
class QueuedTrackReadConformanceTest {

    enum class Reader(val awaitOne: suspend () -> Any?) {
        MANGA({
            val repository = mockk<TrackRepository> { coEvery { getTrackById(any()) } throws ReadFailed() }
            GetTracks(repository).awaitOne(1L)
        }),
        NOVEL({
            val repository = mockk<NovelTrackRepository> { coEvery { getTrackById(any()) } throws ReadFailed() }
            GetNovelTracks(repository, mockk(relaxed = true), mockk(relaxed = true)).awaitOne(1L)
        }),
    }

    @ParameterizedTest
    @EnumSource(Reader::class)
    fun `a failed read of a queued track is not reported as a missing one`(reader: Reader) = runTest {
        val _ = shouldThrow<ReadFailed> { reader.awaitOne() }
    }

    private class ReadFailed : Exception()
}
