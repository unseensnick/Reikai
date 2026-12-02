package reikai.domain.novel.interactor

import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import reikai.domain.novel.NovelChapterRepository
import reikai.domain.novel.NovelCompletionLatch
import reikai.domain.novel.model.NovelChapter
import reikai.domain.novel.track.PushNovelUnread
import reikai.domain.track.source.SourceTrackerDispatcher
import kotlin.time.Instant

class SetNovelReadStatusTest {

    private fun chapter(id: Long, novelId: Long = 1L, read: Boolean = false, progress: Long = 0L) = NovelChapter(
        id = id, novelId = novelId, url = "", name = "", read = read, bookmark = false,
        lastTextProgress = progress, chapterNumber = id.toDouble(), sourceOrder = id,
        dateFetch = Instant.fromEpochMilliseconds(0L),
        dateUpload = null, page = "",
    )

    private fun interactor(
        chapterRepository: NovelChapterRepository = mockk(relaxed = true) {
            coEvery { setReadBulk(any(), any()) } returns true
        },
        deleteAfterRead: DeleteNovelChaptersAfterRead = mockk(relaxed = true),
        sourceTracker: SourceTrackerDispatcher = mockk(relaxed = true),
        pushNovelUnread: PushNovelUnread = mockk(relaxed = true),
    ) = SetNovelReadStatus(chapterRepository, deleteAfterRead, sourceTracker, pushNovelUnread, NovelCompletionLatch())

    @Test
    fun `an unread hands the trackers only the chapters that were read`() = runTest {
        val push = mockk<PushNovelUnread>(relaxed = true)
        val read = chapter(1, read = true)

        val _ = interactor(pushNovelUnread = push)
            .await(read = false, chapters = listOf(read, chapter(2, read = false, progress = 5L)))

        verify { push.launch(listOf(read)) }
    }

    @Test
    fun `a read hands the unread push nothing`() = runTest {
        val push = mockk<PushNovelUnread>(relaxed = true)

        val _ = interactor(pushNovelUnread = push).await(read = true, chapters = listOf(chapter(1, read = false)))

        verify(exactly = 0) { push.launch(any()) }
    }

    @Test
    fun `marking read updates only the chapters that are not already read`() = runTest {
        val chapterRepo = mockk<NovelChapterRepository>(relaxed = true)

        val _ = interactor(chapterRepository = chapterRepo)
            .await(read = true, chapters = listOf(chapter(1, read = false), chapter(2, read = true)))

        coVerify { val _ = chapterRepo.setReadBulk(listOf(1L), true) }
    }

    @Test
    fun `marking read when every chapter is already read is a no-op`() = runTest {
        val result = interactor()
            .await(read = true, chapters = listOf(chapter(1, read = true), chapter(2, read = true)))

        result shouldBe SetNovelReadStatus.Result.NoChapters
    }

    @Test
    fun `marking read hands the delete the chapters as written`() = runTest {
        val deleteAfterRead = mockk<DeleteNovelChaptersAfterRead>(relaxed = true)
        val chA = chapter(1, novelId = 10L)
        val chB = chapter(2, novelId = 20L)

        val _ = interactor(deleteAfterRead = deleteAfterRead).await(read = true, chapters = listOf(chA, chB))

        coVerify { deleteAfterRead.await(listOf(chA.copy(read = true), chB.copy(read = true))) }
    }

    @Test
    fun `marking unread never deletes downloads`() = runTest {
        val deleteAfterRead = mockk<DeleteNovelChaptersAfterRead>(relaxed = true)

        val _ = interactor(deleteAfterRead = deleteAfterRead)
            .await(read = false, chapters = listOf(chapter(1, read = true)))

        coVerify(exactly = 0) { deleteAfterRead.await(any()) }
    }
}
