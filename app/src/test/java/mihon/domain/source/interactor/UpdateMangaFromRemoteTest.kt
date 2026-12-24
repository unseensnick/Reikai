package mihon.domain.source.interactor

import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.model.SMangaUpdate
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import reikai.domain.chapter.NoLocalVolumes
import reikai.domain.entry.EntryId
import reikai.domain.entry.signedKey
import reikai.domain.local.LocalSeriesLocks
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.model.MangaCover
import tachiyomi.domain.manga.model.MangaRemoteUpdate
import tachiyomi.domain.manga.repository.MangaRepository

class UpdateMangaFromRemoteTest {

    private fun updateFromRemote(mangaRepository: MangaRepository) = UpdateMangaFromRemote(
        sourceManager = mockk(relaxed = true),
        chapterRepository = mockk(relaxed = true),
        mangaRepository = mangaRepository,
        syncChaptersWithSource = mockk(relaxed = true),
        coverCache = mockk(relaxed = true),
        libraryPreferences = LibraryPreferences(InMemoryPreferenceStore()),
        downloadManager = mockk(relaxed = true),
        seriesLocks = LocalSeriesLocks(NoLocalVolumes).apply { open() },
    )

    @Test
    fun `an extension built against a missing app method fails as an Exception callers already handle`() = runTest {
        // An online source, so the lock asks nothing of it and the refresh reaches the extension's call.
        val source = mockk<Source> {
            every { id } returns 7L
            coEvery { getMangaUpdate(any(), any(), any(), any()) } throws NoSuchMethodError("okhttp3.Foo.bar")
        }

        val result =
            updateFromRemote(mockk(relaxed = true))(source, Manga.create(), fetchDetails = true, fetchChapters = true)

        result.exceptionOrNull().shouldBeInstanceOf<Exception>()
    }

    /** A library update holds the rows it started from, and a source asked for chapters alone hands the manga back. */
    @Test
    fun `an update of the chapters alone keeps details stored since its row was read`() = runTest {
        val held = Manga.create().copy(id = 1L, url = "/1", author = "Old")
        val stored = mutableListOf<MangaRemoteUpdate>()
        val repository = mockk<MangaRepository> {
            coEvery { getMangaById(1L) } returns held.copy(author = "New")
            coEvery { updateRemote(capture(stored)) } returns true
        }
        val source = mockk<Source> {
            every { id } returns 7L
            coEvery { getMangaUpdate(any(), any(), any(), any()) } answers { SMangaUpdate(firstArg(), emptyList()) }
        }

        val _ = updateFromRemote(repository)(source, held, fetchChapters = true).getOrThrow()

        stored.single().author shouldBe "New"
    }
}
