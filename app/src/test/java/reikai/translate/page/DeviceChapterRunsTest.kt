package reikai.translate.page

import android.content.Context
import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.data.download.DownloadProvider
import eu.kanade.tachiyomi.ui.reader.loader.DownloadPageLoader
import eu.kanade.tachiyomi.ui.reader.model.ReaderChapter
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.test.runTest
import mihon.core.archive.ArchiveEntry
import mihon.core.archive.ArchiveReader
import mihon.core.archive.archiveReader
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import reikai.translate.Consent
import reikai.translate.TranslationCaller
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.manga.model.Manga

class DeviceChapterRunsTest {

    private val chapter = Chapter.create().copy(id = 1, name = "Chapter 1", url = "/c1")
    private val manga = Manga.create().copy(id = 1, title = "Title")

    @BeforeEach
    fun setUp() = mockkStatic(EXTENSIONS)

    @AfterEach
    fun tearDown() = unmockkStatic(EXTENSIONS)

    // The queue names a chapter of no pages as such, where a loader that threw would read as an unknown failure
    @ParameterizedTest
    @ValueSource(strings = ["folder", "archive"])
    fun `a download left empty runs as a chapter of no pages`(kind: String) = runTest {
        val context = mockk<Context>()
        val download = mockk<UniFile> {
            every { isFile } returns (kind == "archive")
            every { listFiles() } returns emptyArray()
        }
        every { download.archiveReader(any()) } returns mockk<ArchiveReader>(relaxed = true) {
            every { useEntries(any<(Sequence<ArchiveEntry>) -> Any>()) } answers
                { firstArg<(Sequence<ArchiveEntry>) -> Any>()(emptySequence()) }
        }
        val provider = mockk<DownloadProvider> {
            coEvery { findChapterDir(any(), any(), any(), any(), any()) } returns
                download
        }
        val manager = DownloadManager(
            context, provider, mockk(), mockk(), mockk(), mockk(), mockk(), mockk(), mockk(), mockk(), mockk(), mockk(),
        )
        val pages = mockk<DevicePages> {
            coEvery { open(any(), any()) } returns
                DownloadPageLoader(context, ReaderChapter(chapter), manga, mockk(), manager, provider)
        }

        val ran = DeviceChapterRuns(pages, mockk(), mockk())
            .run(mockk(), chapter, manga, TranslationCaller(Consent.KeptOnly) { true })

        ran?.pages shouldBe 0
    }

    private companion object {
        const val EXTENSIONS = "mihon.core.archive.UniFileExtensionsKt"
    }
}
