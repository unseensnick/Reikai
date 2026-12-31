package eu.kanade.domain.track.interactor

import android.content.Context
import eu.kanade.tachiyomi.data.track.BaseTracker
import eu.kanade.tachiyomi.data.track.EnhancedTracker
import eu.kanade.tachiyomi.data.track.TrackerManager
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import reikai.domain.library.ReikaiLibraryPreferences
import reikai.domain.manga.GetTracksInGroup
import reikai.domain.manga.MangaMergeManager
import reikai.domain.novel.track.TrackNovelChapter
import reikai.domain.track.mangaTrackingQueue
import reikai.domain.track.novelTrackingQueue
import reikai.presentation.recents.EmittingPreferenceStore
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.track.interactor.GetTracks
import tachiyomi.domain.track.model.Track
import tachiyomi.domain.track.model.TrackDate
import eu.kanade.tachiyomi.data.database.models.Track as DbTrack

/** A chapter read on one source of a merged series, where a server tracker is bound on another. */
class TrackChapterTest {

    private val pushedToServer = mutableListOf<Double>()

    private val server = mockk<BaseTracker>(relaxed = true, moreInterfaces = arrayOf(EnhancedTracker::class)) {
        every { id } returns SERVER_ID
        every { toTrackDate(any()) } answers { TrackDate.Moment(firstArg()) }
        every { isLoggedIn } returns true
        coEvery { refresh(any()) } answers { firstArg() }
        coEvery { update(any(), any()) } answers {
            firstArg<DbTrack>().also { pushedToServer += it.last_chapter_read }
        }
    }

    private var bound = serverRow()
    private val trackChapter = TrackChapter(
        getTracks = GetTracksInGroup(
            preferences = ReikaiLibraryPreferences(EmittingPreferenceStore()),
            getTracks = mockk<GetTracks> {
                coEvery { await(WEB_COPY) } returns emptyList()
                coEvery { await(SERVER_COPY) } answers { listOf(bound) }
                coEvery { awaitOne(any()) } answers { bound }
            },
            mergeManager = mockk<MangaMergeManager> {
                every { relatedIdsChanges() } returns flowOf(Unit)
                coEvery { relatedIdsList(any()) } returns listOf(WEB_COPY, SERVER_COPY)
            },
            serverTracks = { true },
        ),
        trackerManager = mockk<TrackerManager> { every { get(SERVER_ID) } returns server },
        upsertTrack = mockk(relaxed = true),
        delayedTrackingStore = mangaTrackingQueue(),
        dropUnreadProgress = mockk(relaxed = true) {
            coEvery { sourceNumbers(SERVER_COPY, any()) } returns listOf(105.0)
        },
    )

    @Test
    fun `a chapter read on a sibling source is not pushed to the server`() = runTest {
        val _ = trackChapter.await(mockk<Context>(relaxed = true), WEB_COPY, 40.0, emptyList())

        pushedToServer.shouldBeEmpty()
    }

    @Test
    fun `a chapter read on the source the server serves is pushed to it`() = runTest {
        val _ = trackChapter.await(mockk<Context>(relaxed = true), SERVER_COPY, 40.0, emptyList())

        pushedToServer shouldContainExactly listOf(40.0)
    }

    @Test
    fun `a server bound on another source cannot prompt on a mark`() = runTest {
        val _ = trackChapter.await(mockk(), WEB_COPY, 45.0, listOf(readOn(WEB_COPY)), confirm = {
            error("Sibling server")
        })

        pushedToServer.shouldBeEmpty()
    }

    // The page is the web source's, and the mark was made under the server source's chip or across both
    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `a chapter marked on the server's own source reaches it from another's page`(isBoth: Boolean) = runTest {
        val read = listOfNotNull(readOn(SERVER_COPY), readOn(WEB_COPY).takeIf { isBoth })
        val _ = trackChapter.await(mockk(relaxed = true), WEB_COPY, 45.0, read)

        pushedToServer shouldContainExactly listOf(105.0)
    }

    @Test
    fun `a restored server row cannot prompt on a novel`() = runTest {
        val novel = TrackNovelChapter(
            getNovelTracks = mockk {
                coEvery { awaitGroup(WEB_COPY) } returns listOf(mockk { every { trackerId } returns SERVER_ID })
            },
            trackerManager = mockk { every { get(SERVER_ID) } returns server },
            upsertNovelTrack = mockk(),
            delayedTrackingStore = novelTrackingQueue(),
            pushNovelUnread = mockk(),
        )
        val _ = novel.await(mockk(), WEB_COPY, 45.0, listOf(mockk()), confirm = { error("Novel server") })

        pushedToServer.shouldBeEmpty()
    }

    @Test
    fun `the source number on the prompt reaches its server even when the trunk is behind`() = runTest {
        bound = bound.copy(lastChapterRead = 104.0)
        val offered = mutableListOf<Double>()
        val _ = trackChapter.await(mockk(), SERVER_COPY, 45.0, listOf(readOn(SERVER_COPY)), confirm = { targets ->
            offered += targets.single().second
            true
        })

        offered shouldContainExactly listOf(105.0)
        pushedToServer shouldContainExactly offered
    }

    @Test
    fun `a title rebound during the prompt cannot receive the approved update`() = runTest {
        val offered = mutableListOf<Double>()
        val _ = trackChapter.await(mockk(), SERVER_COPY, 45.0, listOf(readOn(SERVER_COPY)), confirm = { targets ->
            offered += targets.single().second
            bound = bound.copy(remoteId = 20L)
            true
        })

        offered shouldContainExactly listOf(105.0)
        pushedToServer.shouldBeEmpty()
    }

    private fun readOn(source: Long) = Chapter.create().copy(id = 1L, mangaId = source)

    private fun serverRow() = Track(
        id = 5L,
        mangaId = SERVER_COPY,
        trackerId = SERVER_ID,
        remoteId = 9L,
        libraryId = null,
        title = "t",
        lastChapterRead = 10.0,
        totalChapters = 0L,
        status = 0L,
        score = 0.0,
        remoteUrl = "",
        startDate = null,
        finishDate = null,
        private = false,
    )

    private companion object {
        const val WEB_COPY = 1L
        const val SERVER_COPY = 2L
        const val SERVER_ID = 6L
    }
}
