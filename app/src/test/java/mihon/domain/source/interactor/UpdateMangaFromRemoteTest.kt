package mihon.domain.source.interactor

import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.data.library.canFetchDetailsForChapters
import eu.kanade.tachiyomi.data.library.legacySourceIds
import eu.kanade.tachiyomi.extension.model.Extension
import eu.kanade.tachiyomi.source.CatalogueSource
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.model.SMangaUpdate
import eu.kanade.tachiyomi.source.online.MetadataSource
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Test
import reikai.domain.chapter.NoLocalVolumes
import reikai.domain.local.LocalSeriesLocks
import rx.Observable
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.model.MangaRemoteUpdate
import tachiyomi.domain.manga.repository.MangaRepository
import tachiyomi.source.local.LocalSource

class UpdateMangaFromRemoteTest {

    private fun updateFromRemote(
        mangaRepository: MangaRepository,
        downloads: DownloadManager = mockk(relaxed = true),
    ) = UpdateMangaFromRemote(
        sourceManager = mockk(relaxed = true),
        chapterRepository = mockk(relaxed = true),
        mangaRepository = mangaRepository,
        syncChaptersWithSource = mockk(relaxed = true),
        coverCache = mockk(relaxed = true),
        libraryPreferences = LibraryPreferences(InMemoryPreferenceStore()),
        downloadManager = downloads,
        seriesLocks = LocalSeriesLocks(NoLocalVolumes).apply { open() },
    )

    @Test
    fun `a protected folder keeps the manga title without dropping other metadata`() = runTest {
        val held = Manga.create().copy(id = 1, source = 7, title = "Old", url = "/1")
        val updates = mutableListOf<MangaRemoteUpdate>()
        val repository = mockk<MangaRepository> {
            coEvery { getMangaById(1L) } returns held
            coEvery { updateRemote(capture(updates)) } returns true
        }
        val downloads = mockk<DownloadManager> {
            coEvery { renameManga(held, "Renamed", any()) } returns null
        }
        val source = mockk<Source> {
            every { id } returns 7L
            coEvery { getMangaUpdate(any(), any(), true, false) } returns SMangaUpdate(
                SManga.create().apply {
                    title = "Renamed"
                    author = "Updated"
                },
                emptyList(),
            )
        }

        val _ = updateFromRemote(repository, downloads)(source, held, fetchDetails = true).getOrThrow()

        updates.single().title shouldBe null
        updates.single().author shouldBe "Updated"
    }

    /** Each may send a request of its own on API 1.7. */
    @Test
    fun `a refresh asks a source once for the series and once for its chapters`() = runTest {
        val asked = mutableListOf<String>()
        val source = mockk<Source> {
            every { id } returns 7L
            coEvery { getMangaUpdate(any(), any(), any(), any()) } returns SMangaUpdate(
                manga = {
                    asked += "series"
                    SManga.create().apply { title = "A" }
                },
                chapters = {
                    asked += "chapters"
                    listOf(SChapter.create().apply { url = "/1" })
                },
            )
        }

        val _ = updateFromRemote(mockk(relaxed = true))(
            source,
            Manga.create(),
            fetchDetails = true,
            fetchChapters = true,
        )

        asked.sorted() shouldBe listOf("chapters", "series")
    }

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

    @Test
    fun `an extension that leaves the title unset returns an empty title`() {
        SManga.create().title shouldBe ""
    }

    @Test
    fun `a legacy chapter check survives a broken details endpoint with metadata off`() = runTest {
        val legacy = object : CatalogueSource {
            override val id = 7L
            override val name = "Example"
            override val lang = "en"
            override val supportsLatest = false

            @Deprecated("Legacy bridge")
            override fun fetchMangaDetails(manga: SManga): Observable<SManga> =
                Observable.error(IllegalStateException("Details unavailable"))

            @Deprecated("Legacy bridge")
            override fun fetchChapterList(manga: SManga): Observable<List<SChapter>> =
                Observable.just(listOf(SChapter.create().apply { url = "/1" }))
        }
        val loaded = mockk<Extension.Loaded> {
            every { libVersion } returns 1.4
            every { sources } returns listOf(legacy)
        }
        val current = mockk<Extension.Loaded> {
            every { libVersion } returns 1.6
            every { sources } returns listOf(mockk { every { id } returns 8L })
        }
        val skipped = listOf(loaded, current).legacySourceIds()
        skipped shouldBe setOf(7L)
        val manga = SManga.create()
        val fetchDetails = legacy.canFetchDetailsForChapters(skipped)
        val result = legacy.getMangaUpdate(manga, emptyList(), fetchDetails, true)
        result.chapters().single().url shouldBe "/1"
        val failure = runCatching { legacy.getMangaUpdate(manga, emptyList(), true, true) }.exceptionOrNull()
        failure.shouldBeInstanceOf<IllegalStateException>()
    }

    @Test
    fun `sources with their own detail writes keep chapter checks independent`() {
        val local = mockk<Source> { every { id } returns LocalSource.ID }
        val enhanced = mockk<MetadataSource<*, *>> { every { id } returns 7L }
        val combined = mockk<Source> { every { id } returns 8L }

        local.canFetchDetailsForChapters(emptySet()) shouldBe false
        enhanced.canFetchDetailsForChapters(emptySet()) shouldBe false
        combined.canFetchDetailsForChapters(emptySet()) shouldBe true
    }

    /** A library update may hold an older row when a source sends fresh details along with the chapters. */
    @Test
    fun `an update of the chapters alone keeps details stored since its row was read`() = runTest {
        val held = Manga.create().copy(id = 1L, url = "/1", author = "Old")
        val stored = mutableListOf<JsonObject>()
        var current = held
        val repository = mockk<MangaRepository> {
            coEvery { getMangaById(1L) } answers { current }
            coEvery { updateRemoteMemo(1L, capture(stored)) } returns Unit
        }
        val source = mockk<Source> {
            every { id } returns 7L
            coEvery { getMangaUpdate(any(), any(), true, true) } answers {
                current = held.copy(author = "New")
                SMangaUpdate(
                    SManga.create().apply {
                        author = "Remote"
                        memo = buildJsonObject { put("cursor", 42) }
                    },
                    emptyList(),
                )
            }
        }

        val result = updateFromRemote(repository)(
            source,
            held,
            fetchDetails = true,
            fetchChapters = true,
            updateDetails = false,
        ).getOrThrow()

        result.manga.author shouldBe "New"
        stored.single() shouldBe buildJsonObject { put("cursor", 42) }
    }
}
