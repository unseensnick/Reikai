package eu.kanade.domain.track.interactor

import eu.kanade.tachiyomi.data.track.EnhancedTracker
import eu.kanade.tachiyomi.data.track.Tracker
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import tachiyomi.domain.chapter.interactor.GetChaptersByMangaId
import tachiyomi.domain.chapter.interactor.UpdateChapter
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.chapter.model.ChapterUpdate
import tachiyomi.domain.track.model.Track

/** What a manga server's reading progress does to the local chapters when a tracker binds or refreshes. */
class SyncChapterProgressWithTrackTest {

    private var marked: List<ChapterUpdate>? = null

    private fun sync(
        readLocally: Set<Double> = emptySet(),
        alter: (List<Chapter>) -> List<Chapter> = { it },
    ) = SyncChapterProgressWithTrack(
        updateChapter = mockk<UpdateChapter> {
            coEvery { awaitAll(any()) } answers {
                marked = firstArg()
                true
            }
        },
        upsertTrack = mockk(relaxed = true),
        getChaptersByMangaId = mockk<GetChaptersByMangaId> {
            coEvery { await(any()) } returns alter(
                listOf(0.0, 1.0, 2.0, 3.0).map { number ->
                    Chapter.create().copy(
                        id = (number * 10).toLong(),
                        mangaId = 1L,
                        chapterNumber = number,
                        read = number in readLocally,
                    )
                },
            )
        },
    )

    @Test
    fun `two possible copies make incoming progress irreversible`() = runTest {
        sync { it + it.last().copy(id = 31L) }.await(1L, track(3.0), server)

        marked shouldBe emptyList()
    }

    @Test
    fun `a deliberate unread survives an incoming advance`() = runTest {
        sync { chapters ->
            chapters.map { it.copy(match = it.match.copy(explicitUnread = true)) }
        }.await(1L, track(3.0), server)

        marked shouldBe emptyList()
    }

    @Test
    fun `an incoming advance cannot overwrite a partially read chapter`() = runTest {
        sync { chapters -> chapters.map { it.copy(lastPageRead = 2) } }.await(1L, track(3.0), server)

        marked shouldBe emptyList()
    }

    private val server = mockk<Tracker>(relaxed = true, moreInterfaces = arrayOf(EnhancedTracker::class))

    private fun track(lastChapterRead: Double) = Track(
        id = 5L,
        mangaId = 1L,
        trackerId = 6L,
        remoteId = 9L,
        libraryId = null,
        title = "t",
        lastChapterRead = lastChapterRead,
        totalChapters = 0L,
        status = 0L,
        score = 0.0,
        remoteUrl = "",
        startDate = null,
        finishDate = null,
        private = false,
    )

    @Test
    fun `a server with no progress marks nothing read, a chapter numbered 0 included`() = runTest {
        sync().await(mangaId = 1L, remoteTrack = track(lastChapterRead = 0.0), tracker = server)

        marked shouldBe emptyList()
    }

    @Test
    fun `nothing read on either side pushes nothing to the server`() = runTest {
        sync().await(mangaId = 1L, remoteTrack = track(lastChapterRead = 0.0), tracker = server)

        coVerify(exactly = 0) { val _ = server.update(any(), any()) }
    }

    @Test
    fun `progress read locally is pushed to the server`() = runTest {
        sync(
            readLocally = setOf(0.0, 1.0),
        ).await(mangaId = 1L, remoteTrack = track(lastChapterRead = 0.0), tracker = server)

        coVerify { val _ = server.update(match { it.last_chapter_read == 1.0 }, any()) }
    }

    @Test
    fun `binding a server marks only its uniquely identified chapter`() = runTest {
        sync().await(mangaId = 1L, remoteTrack = track(lastChapterRead = 2.0), tracker = server)

        marked?.map { it.id } shouldBe listOf(20L)
    }

    @Test
    fun `refresh cannot close a local gap at a previously reported number`() = runTest {
        sync().await(1L, track(2.0), server, previousProgress = 2.0)

        marked shouldBe emptyList()
    }

    @Test
    fun `a completed chapter above a gap advances the service without filling the gap`() = runTest {
        sync(setOf(3.0)).await(1L, track(2.0), server)

        marked shouldBe emptyList()
        coVerify { val _ = server.update(match { it.last_chapter_read == 3.0 }, any()) }
    }
}
