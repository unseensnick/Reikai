package eu.kanade.domain.chapter.interactor

import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import reikai.domain.manga.DropUnreadProgress
import reikai.presentation.recents.EmittingPreferenceStore
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.download.service.DownloadPreferences

/** What the trackers' waiting progress hears of a manga mark; the novel half is in SetNovelReadStatusTest. */
class SetReadStatusUnreadTest {

    private val dropUnread = mockk<DropUnreadProgress>(relaxed = true)
    private val setReadStatus = SetReadStatus(
        downloadPreferences = DownloadPreferences(EmittingPreferenceStore()),
        deleteDownload = mockk(),
        mangaRepository = mockk(),
        chapterRepository = mockk(relaxed = true),
        sourceTracker = mockk(relaxed = true),
        dropUnreadProgress = dropUnread,
    )
    private val read = Chapter.create().copy(id = 1L, mangaId = 1L, read = true)
    private val started = Chapter.create().copy(id = 2L, mangaId = 1L, lastPageRead = 5)

    @Test
    fun `an unread hands over only the chapters that were read`() = runTest {
        val _ = setReadStatus.await(false, read, started)

        verify(exactly = 1) { dropUnread.launch(listOf(read)) }
    }

    @Test
    fun `a read hands over nothing`() = runTest {
        val _ = setReadStatus.await(true, started)

        verify(exactly = 0) { dropUnread.launch(any()) }
    }
}
