package reikai.presentation.track

import eu.kanade.tachiyomi.data.track.BaseTracker
import eu.kanade.tachiyomi.data.track.Tracker
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.MethodSource
import reikai.domain.entry.EntryId
import reikai.domain.track.EntryTrackPort
import reikai.domain.track.EntryTrackPorts
import reikai.domain.track.TrackFieldMutations
import reikai.domain.track.TrackWriter
import tachiyomi.domain.track.model.Track
import tachiyomi.domain.track.model.TrackDate
import eu.kanade.tachiyomi.data.database.models.Track as DbTrack

/** The track sheet's pickers, whose routes carry ids only, for both content types. */
@OptIn(ExperimentalCoroutinesApi::class)
class EntryTrackSelectorModelTest {

    private val written = mutableListOf<DbTrack>()
    private val scores = mutableListOf<String>()
    private val stored = MutableStateFlow(listOf(track(lastChapterRead = 5.0)))
    private val tracker = mockk<BaseTracker>(relaxed = true) { every { id } returns TRACKER_ID }

    private val fakeWriter = object : TrackWriter {
        override suspend fun setRemoteStatus(tracker: Tracker, track: DbTrack, status: Long) {
            written += track
        }
        override suspend fun setRemoteLastChapterRead(tracker: Tracker, track: DbTrack, chapterNumber: Int) {
            TrackFieldMutations.applyLastChapterRead(tracker, track, chapterNumber)
            written += track
        }
        override suspend fun setRemoteScore(tracker: Tracker, track: DbTrack, scoreString: String) {
            scores += scoreString
        }
        override suspend fun setRemoteStartDate(tracker: Tracker, track: DbTrack, date: TrackDate?) = Unit
        override suspend fun setRemoteFinishDate(tracker: Tracker, track: DbTrack, date: TrackDate?) = Unit
        override suspend fun setRemotePrivate(tracker: Tracker, track: DbTrack, private: Boolean) = Unit
    }

    @AfterEach
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @ParameterizedTest
    @MethodSource("entries")
    fun `an edit writes the binding as stored now, not as the page opened on it`(entry: EntryId) = runTest {
        val model = EntryTrackStatusSelectorRoute.Model(
            TRACKER_ID,
            ROW_ID,
            entry,
            appScope(),
            trackerManager(),
            ports(),
        )
        stored.value = listOf(track(lastChapterRead = 8.0))

        model.setStatus()

        written.single().last_chapter_read shouldBe 8.0
    }

    /** A merged series can hold a row of its own for the tracker beside the one the sheet shows. */
    @ParameterizedTest
    @MethodSource("entries")
    fun `an edit reaches the row the sheet showed, not the entry's own copy`(entry: EntryId) = runTest {
        stored.value = listOf(track(lastChapterRead = 5.0), track(lastChapterRead = 12.0, id = SIBLING_ROW_ID))
        val model =
            EntryTrackStatusSelectorRoute.Model(
                TRACKER_ID,
                SIBLING_ROW_ID,
                entry,
                appScope(),
                trackerManager(),
                ports(),
            )

        model.setStatus()

        written.single().last_chapter_read shouldBe 12.0
    }

    /** A binding removed elsewhere, or before a restored sheet reopened, leaves the page nothing to edit. */
    @ParameterizedTest
    @MethodSource("entries")
    fun `a picker opened on a binding that is gone says so`(entry: EntryId) = runTest {
        stored.value = emptyList()

        val model = EntryTrackStatusSelectorRoute.Model(
            TRACKER_ID,
            ROW_ID,
            entry,
            appScope(),
            trackerManager(),
            ports(),
        )

        model.state.value shouldBe TrackPage.Gone
    }

    @Test
    fun `the remove page holds its binding as loading until the read lands`() = runTest {
        val _ = appScope()

        val model = EntryTrackerRemoveRoute.Model(
            EntryId.Manga(1L),
            TRACKER_ID,
            ROW_ID,
            mockk(),
            trackerManager(),
            ports(tracks = MutableSharedFlow()),
        )

        model.track.value shouldBe TrackPage.Loading
    }

    @Test
    fun `confirming the chapter picker unmoved keeps fractional progress`() = runTest {
        stored.value = listOf(track(lastChapterRead = 12.5))
        val model = chapterModel()

        model.setChapter()

        written shouldBe emptyList()
    }

    @Test
    fun `a moved chapter picker writes the picked chapter`() = runTest {
        stored.value = listOf(track(lastChapterRead = 12.5))
        val model = chapterModel()
        model.setSelection(13)

        model.setChapter()

        written.single().last_chapter_read shouldBe 13.0
    }

    /** Comick holds 7.5 while its wheel holds whole scores, and opening it on 5 sent that instead. */
    @Test
    fun `a score the wheel cannot show opens on its whole number and is kept unless the wheel moves`() = runTest {
        every { tracker.getScoreList() } returns (0..10).map(Int::toString)
        every { tracker.displayScore(any()) } returns "7.5"
        val model =
            EntryTrackScoreSelectorRoute.Model(
                TRACKER_ID,
                ROW_ID,
                EntryId.Manga(1L),
                appScope(),
                trackerManager(),
                ports(),
            )

        model.state.value shouldBe TrackPage.Loaded(EntryTrackScoreSelectorRoute.Model.State("7", rounded = "7"))
        model.setSelection("7")
        model.setScore()
        scores shouldBe emptyList()

        model.setSelection("8")
        model.setScore()
        scores shouldBe listOf("8")
    }

    /** MangaBaka rates in steps, and a step of 10 opened a stored 75 on 50. */
    @ParameterizedTest
    @CsvSource("75,70", "0.4,10", "99,100")
    fun `a score between two steps opens on the nearest one that is a score`(score: String, row: String) {
        val steps = (0..100 step 10).map(Int::toString)

        EntryTrackScoreSelectorRoute.Model.State.of(score, steps) shouldBe
            EntryTrackScoreSelectorRoute.Model.State(row, rounded = row)
    }

    private fun TestScope.chapterModel() =
        EntryTrackChapterSelectorRoute.Model(
            TRACKER_ID,
            ROW_ID,
            EntryId.Manga(1L),
            appScope(),
            trackerManager(),
            ports(),
        )

    private fun TestScope.appScope(): CoroutineScope {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        return CoroutineScope(dispatcher)
    }

    private fun trackerManager() = mockk<eu.kanade.tachiyomi.data.track.TrackerManager> {
        every { get(TRACKER_ID) } returns tracker
    }

    private fun ports(tracks: Flow<List<Track>> = stored): EntryTrackPorts {
        val port = mockk<EntryTrackPort> {
            coEvery { track(any()) } coAnswers { tracks.first().find { it.id == firstArg<Long>() } }
            every { writer } returns fakeWriter
        }
        return mockk { every { of(any()) } returns port }
    }

    companion object {
        private const val TRACKER_ID = 5L
        private const val ROW_ID = 1L
        private const val SIBLING_ROW_ID = 2L

        @JvmStatic
        fun entries() = listOf(EntryId.Manga(1L), EntryId.Novel(1L))

        private fun track(lastChapterRead: Double, id: Long = ROW_ID) = Track(
            id = id,
            mangaId = 1L,
            trackerId = TRACKER_ID,
            remoteId = 7L,
            libraryId = null,
            title = "entry",
            lastChapterRead = lastChapterRead,
            totalChapters = 40L,
            status = 1L,
            score = 0.0,
            remoteUrl = "",
            startDate = null,
            finishDate = null,
            private = false,
        )
    }
}
