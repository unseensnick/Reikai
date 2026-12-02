package reikai.domain.recommendation.taste

import eu.kanade.tachiyomi.data.track.Tracker
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import reikai.presentation.recents.EmittingPreferenceStore

/**
 * The cache may only hold rows for trackers the user still pulls from. Nothing else enforces it:
 * the read path takes every cached row, so a tracker whose pull was turned off would keep shaping
 * the taste profile forever.
 */
class RefreshTrackerLibraryTest {

    private class FakeFetcher(
        trackerId: Long,
        pullRequested: Boolean,
        loggedIn: Boolean = true,
    ) : TrackerLibraryFetcher {
        override val tracker = mockk<Tracker> {
            every { id } returns trackerId
            every { isLoggedIn } returns loggedIn
        }
        override val pullPreference = EmittingPreferenceStore().getBoolean("pull", pullRequested)
        override suspend fun fetchLibrary(): List<TrackedEntry> = emptyList()
    }

    /** A pull that holds until [release] completes, as a large library does. */
    private class BlockingFetcher(val release: CompletableDeferred<Unit>) : TrackerLibraryFetcher {
        override val tracker = mockk<Tracker> {
            every { id } returns 1L
            every { isLoggedIn } returns true
        }
        override val pullPreference = EmittingPreferenceStore().getBoolean("pull", true)
        override suspend fun fetchLibrary(): List<TrackedEntry> {
            release.await()
            return emptyList()
        }
    }

    @Test
    fun `a second manual refresh inside the cooldown is refused`() {
        val library = RefreshTrackerLibrary(emptyList(), RecordingRepository())
        val _ = library.tryStartManual(now = 1_000_000)

        library.tryStartManual(now = 1_059_999) shouldBe false
    }

    @Test
    fun `a manual refresh is accepted once the cooldown has passed`() {
        val library = RefreshTrackerLibrary(emptyList(), RecordingRepository())
        val _ = library.tryStartManual(now = 1_000_000)

        library.tryStartManual(now = 1_060_000) shouldBe true
    }

    @Test
    fun `the manual gate answers while a pull is still running`() = runTest {
        val release = CompletableDeferred<Unit>()
        val library = RefreshTrackerLibrary(listOf(BlockingFetcher(release)), RecordingRepository())
        launch { library.await() }
        runCurrent()

        val answer = library.tryStartManual(now = 1_000_000)
        release.complete(Unit)

        answer shouldBe true
    }

    private class RecordingRepository : TasteLibraryRepository {
        val deletedTrackers = mutableListOf<Long>()
        val replacedTrackers = mutableListOf<Long>()
        override suspend fun getAll(): List<TrackedEntry> = emptyList()
        override suspend fun replaceTracker(trackerId: Long, entries: List<TrackedEntry>, fetchedAt: Long) {
            replacedTrackers += trackerId
        }
        override suspend fun deleteTracker(trackerId: Long) {
            deletedTrackers += trackerId
        }
        override suspend fun lastFetch(trackerId: Long): Long? = null
    }

    @Test
    fun `a tracker the user stopped pulling from loses its cached rows`() = runTest {
        val repository = RecordingRepository()
        val fetchers = listOf(
            FakeFetcher(trackerId = 1L, pullRequested = true),
            FakeFetcher(trackerId = 2L, pullRequested = false),
        )

        RefreshTrackerLibrary(fetchers, repository).await()

        repository.deletedTrackers shouldContainExactly listOf(2L)
    }

    @Test
    fun `a tracker still being pulled from keeps its rows and is refetched`() = runTest {
        val repository = RecordingRepository()
        val fetchers = listOf(FakeFetcher(trackerId = 1L, pullRequested = true))

        RefreshTrackerLibrary(fetchers, repository).await()

        repository.deletedTrackers.shouldContainExactly(emptyList())
        repository.replacedTrackers shouldContainExactly listOf(1L)
    }

    @Test
    fun `a logged-out tracker keeps its cache, so a dropped session does not erase the profile`() = runTest {
        val repository = RecordingRepository()
        val fetchers = listOf(FakeFetcher(trackerId = 1L, pullRequested = true, loggedIn = false))

        RefreshTrackerLibrary(fetchers, repository).await()

        repository.deletedTrackers.shouldContainExactly(emptyList())
        repository.replacedTrackers.shouldContainExactly(emptyList())
    }

    @Test
    fun `the purge also runs when no tracker is left to pull from`() = runTest {
        val repository = RecordingRepository()
        val fetchers = listOf(
            FakeFetcher(trackerId = 1L, pullRequested = false),
            FakeFetcher(trackerId = 2L, pullRequested = false),
        )

        RefreshTrackerLibrary(fetchers, repository).refreshIfStale()

        repository.deletedTrackers shouldContainExactlyInAnyOrder listOf(1L, 2L)
    }
}
