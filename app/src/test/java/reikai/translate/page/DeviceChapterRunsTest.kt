package reikai.translate.page

import android.content.Context
import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.data.download.DownloadProvider
import eu.kanade.tachiyomi.ui.reader.loader.DownloadPageLoader
import eu.kanade.tachiyomi.ui.reader.model.ReaderChapter
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.test.runTest
import mihon.core.archive.ArchiveEntry
import mihon.core.archive.ArchiveReader
import mihon.core.archive.archiveReader
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import reikai.domain.download.DownloadProtection
import reikai.domain.download.downloadRelease
import reikai.domain.download.openDownloadGuard
import reikai.translate.Consent
import reikai.translate.TranslationCaller
import reikai.translate.TranslationRun
import reikai.translate.engine.TranslationFailure
import reikai.translate.engine.TranslationResult.ErrorCode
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
            fileGuard = openDownloadGuard(),
        )
        val pages = mockk<DevicePages> {
            coEvery { open(any(), any()) } returns
                DownloadPageLoader(context, ReaderChapter(chapter), manga, mockk(), manager, provider)
        }

        val ran = DeviceChapterRuns(pages, mockk(), runs(emptyMap()))
            .run(mockk(relaxed = true), chapter, manga, TranslationCaller(Consent.KeptOnly) { true })

        ran?.pages shouldBe 0
    }

    @Test
    fun `translation refuses a reserved file both at selection and when opening an earlier selection`() = runTest {
        val context = mockk<Context>()
        val download = mockk<UniFile> {
            every { isFile } returns false
            every { listFiles() } returns emptyArray()
        }
        val provider = mockk<DownloadProvider> {
            coEvery { findChapterDir(any(), any(), any(), any(), any()) } returns download
        }
        val guard = openDownloadGuard()
        val manager = DownloadManager(
            context, provider, mockk(), mockk(), mockk(), mockk(), mockk(), mockk(), mockk(), mockk(), mockk(), mockk(),
            fileGuard = guard,
        )
        val pages =
            DevicePages(context, mockk { coEvery { getOrStub(manga.source) } returns mockk() }, manager, provider)
        val earlier = checkNotNull(pages.open(chapter, manga))
        coEvery { guard.inspect(any(), any(), any()) } returns DownloadProtection(emptySet(), setOf(chapter.id))

        pages.open(chapter, manga) shouldBe null
        shouldThrow<IllegalStateException> { earlier.getPages() }
        earlier.recycle()
    }

    @Test
    fun `a cached chapter opens its renamed copy without losing unsaved progress`() = runTest {
        val context = mockk<Context>()
        val cached = chapter.copy(mangaId = manga.id, lastPageRead = 12)
        val current = cached.copy(name = "Renamed", lastPageRead = 2)
        val guard = openDownloadGuard()
        coEvery { guard.inspect(any(), any(), listOf(cached.downloadRelease())) } returns
            DownloadProtection(setOf(cached.id), emptySet())
        val provider = mockk<DownloadProvider> {
            coEvery { findChapterDir(current.name, any(), current.url, manga.title, any()) } returns mockk()
        }
        val manager = DownloadManager(
            context, provider, mockk(), mockk(), mockk(), mockk { coEvery { await(cached.id) } returns current },
            mockk(), mockk(), mockk(), mockk(), mockk(), mockk(), guard,
        )
        val reader = ReaderChapter(cached)
        checkNotNull(onDevicePageLoader(context, reader, manga, mockk(), manager, provider))
        reader.chapter.name shouldBe current.name
        reader.chapter.lastPageRead shouldBe 12
    }

    private fun runs(notes: Map<String, String>?) = mockk<TranslationRun> { coEvery { notesOf(any()) } returns notes }

    // A page an engine since changed drew may be kept there, and would be paid for again
    @Test
    fun `a chapter whose folder cannot be read fails as that, its pages closed`() = runTest {
        val loader = mockk<DownloadPageLoader>(relaxed = true)
        val pages = mockk<DevicePages> { coEvery { open(any(), any()) } returns loader }

        val failure = shouldThrow<TranslationFailure> {
            DeviceChapterRuns(pages, mockk(), runs(null))
                .run(mockk(relaxed = true), chapter, manga, TranslationCaller(Consent.KeptOnly) { true })
        }

        failure.code shouldBe ErrorCode.STORAGE_FAILED
        verify { loader.recycle() }
    }

    private companion object {
        const val EXTENSIONS = "mihon.core.archive.UniFileExtensionsKt"
    }
}
