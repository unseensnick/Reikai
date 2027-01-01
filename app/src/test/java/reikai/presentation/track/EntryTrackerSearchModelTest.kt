package reikai.presentation.track

import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.lifecycle.SavedStateHandle
import eu.kanade.tachiyomi.data.track.model.TrackSearch
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import reikai.domain.entry.EntryId
import reikai.domain.track.EntryTrackPort
import reikai.util.mockIoDispatcher
import reikai.util.resetIoDispatcher
import reikai.util.testAppScope

/** The tracker search one model serves for both content types (mihonapp/mihon#4071). */
@OptIn(ExperimentalCoroutinesApi::class)
class EntryTrackerSearchModelTest {

    @AfterEach
    fun tearDown() {
        Dispatchers.resetMain()
        resetIoDispatcher()
    }

    @Test
    fun `a late result from an earlier search does not replace the newer one`() = runTest {
        useTestDispatchers()
        val older = CompletableDeferred<List<TrackSearch>>()
        val newer = listOf(mockk<TrackSearch>(relaxed = true))
        val model = model(
            mockk {
                coEvery { title() } returns ""
                coEvery { search(any(), "old") } coAnswers { older.await() }
                coEvery { search(any(), "new") } returns newer
            },
        )
        model.trackingSearch("old")
        advanceUntilIdle()
        model.trackingSearch("new")
        advanceUntilIdle()

        older.complete(listOf(mockk(relaxed = true)))
        advanceUntilIdle()

        model.state.value.queryResult shouldBe Result.success(newer)
    }

    @Test
    fun `an unbound tracker's search starts from the entry's title read by id`() = runTest {
        useTestDispatchers()
        val model = model(
            mockk {
                coEvery { title() } returns "Edited title"
                coEvery { idFromSource(any()) } returns null
                coEvery { search(any(), any()) } returns emptyList()
            },
        )
        advanceUntilIdle()

        model.query.text.toString() shouldBe "Edited title"
    }

    @Test
    fun `an unbound entry is found by the id its source gives, and by title when that finds nothing`() = runTest {
        useTestDispatchers()
        val byId = listOf(mockk<TrackSearch>(relaxed = true))
        val byTitle = listOf(mockk<TrackSearch>(relaxed = true))
        fun port(sourceId: String) = mockk<EntryTrackPort> {
            coEvery { title() } returns "Title"
            coEvery { idFromSource(TRACKER_ID) } returns sourceId
            coEvery { search(any(), "id:30") } returns byId
            coEvery { search(any(), "id:gone") } throws IllegalStateException("404")
            coEvery { search(any(), "Title") } returns byTitle
        }

        val found = listOf("30", "gone").map { id ->
            model(port(id)).also { advanceUntilIdle() }.state.value.queryResult
        }

        found shouldBe listOf(Result.success(byId), Result.success(byTitle))
    }

    /** The row the sheet showed can be a merged sibling's, and its title is the one to search for again. */
    @Test
    fun `a bound entry is searched for by its row's title`() = runTest {
        useTestDispatchers()
        val model = model(
            mockk(relaxed = true) {
                coEvery { track(BOUND_ROW) } returns mockk(relaxed = true) { every { title } returns "Bound title" }
                coEvery { title() } returns "Title"
            },
            trackId = BOUND_ROW,
        )

        advanceUntilIdle()

        model.query.text.toString() shouldBe "Bound title"
    }

    @Test
    fun `a query typed before the title is read is not replaced by it`() = runTest {
        useTestDispatchers()
        val title = CompletableDeferred<String>()
        val model = model(
            mockk {
                coEvery { title() } coAnswers { title.await() }
            },
        )
        advanceUntilIdle()
        model.query.setTextAndPlaceCursorAtEnd("typed")

        title.complete("Edited title")
        advanceUntilIdle()

        model.query.text.toString() shouldBe "typed"
    }

    @Test
    fun `a pick awaiting the replace confirmation is held by the model`() = runTest {
        useTestDispatchers()
        val model = model(
            mockk {
                coEvery { title() } returns ""
            },
        )
        val pick = mockk<TrackSearch>(relaxed = true)

        model.askToReplace(pick)

        model.state.value.pendingBind shouldBe pick
    }

    private fun TestScope.useTestDispatchers() {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        mockIoDispatcher(dispatcher)
    }

    private fun model(port: EntryTrackPort, trackId: Long? = null) = EntryTrackerSearchRoute.Model(
        entry = EntryId.Manga(1L),
        trackerId = TRACKER_ID,
        trackId = trackId,
        savedState = SavedStateHandle(),
        appScope = testAppScope(),
        context = mockk(),
        trackerManager = mockk { every { get(TRACKER_ID) } returns mockk(relaxed = true) },
        ports = mockk { every { of(any()) } returns port },
    )

    private companion object {
        const val TRACKER_ID = 1L
        const val BOUND_ROW = 6L
    }
}
