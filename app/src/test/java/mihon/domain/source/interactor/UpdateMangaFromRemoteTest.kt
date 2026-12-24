package mihon.domain.source.interactor

import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.model.SMangaUpdate
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.model.MangaRemoteUpdate

class UpdateMangaFromRemoteTest {

    private var storedInitialized: Boolean? = null

    private val updateMangaFromRemote = UpdateMangaFromRemote(
        sourceManager = mockk(relaxed = true),
        chapterRepository = mockk(relaxed = true),
        mangaRepository = mockk(relaxed = true) {
            coEvery { updateRemote(any()) } answers {
                storedInitialized = firstArg<MangaRemoteUpdate>().initialized
                true
            }
        },
        syncChaptersWithSource = mockk(relaxed = true),
        coverCache = mockk(relaxed = true),
        // Real, not relaxed: a relaxed Preference cannot answer get() with a Boolean.
        libraryPreferences = LibraryPreferences(InMemoryPreferenceStore()),
        downloadManager = mockk(relaxed = true),
    )

    @Test
    fun `an extension built against a missing app method fails as an Exception callers already handle`() = runTest {
        val source = mockk<Source> {
            coEvery { getMangaUpdate(any(), any(), any(), any()) } throws NoSuchMethodError("okhttp3.Foo.bar")
        }

        val result = updateMangaFromRemote(source, Manga.create(), fetchDetails = true, fetchChapters = true)

        result.exceptionOrNull().shouldBeInstanceOf<Exception>()
    }

    // The details page fetches a manga's details only while it is not initialized.
    @Test
    fun `a chapters-only fetch leaves a manga without details to be filled in later`() = runTest {
        refresh(initialized = false, fetchDetails = false) shouldBe false
    }

    @Test
    fun `a details fetch marks the manga initialized`() = runTest {
        refresh(initialized = false, fetchDetails = true) shouldBe true
    }

    @Test
    fun `a chapters-only fetch keeps an initialized manga initialized`() = runTest {
        refresh(initialized = true, fetchDetails = false) shouldBe true
    }

    private suspend fun refresh(initialized: Boolean, fetchDetails: Boolean): Boolean? {
        val source = mockk<Source> {
            coEvery { getMangaUpdate(any(), any(), any(), any()) } answers { SMangaUpdate(firstArg(), emptyList()) }
        }
        val manga = Manga.create().copy(title = "Title", initialized = initialized)
        updateMangaFromRemote(source, manga, fetchDetails = fetchDetails, fetchChapters = true).getOrThrow()
        return storedInitialized
    }
}
