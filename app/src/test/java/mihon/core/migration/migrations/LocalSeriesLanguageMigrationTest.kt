package mihon.core.migration.migrations

import com.hippo.unifile.UniFile
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import mihon.core.migration.MigrationContext
import mihon.domain.source.interactor.UpdateMangaFromRemote
import org.junit.jupiter.api.Test
import reikai.domain.novel.NovelRepository
import reikai.domain.novel.model.Novel
import reikai.novel.local.LocalNovelSource
import reikai.presentation.recents.EmittingPreferenceStore
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.repository.MangaRepository
import tachiyomi.domain.storage.service.StorageManager
import tachiyomi.source.local.LocalSource

/** The upgrade reads every local series in the library again, of both types, and nothing else. */
class LocalSeriesLanguageMigrationTest {

    private val rereadManga = mutableListOf<Long>()
    private val rereadNovels = mutableListOf<String>()

    private val preferences = EmittingPreferenceStore()
    private var killedAt: Long? = null
    private var reachable = true
    private val storage = mockk<StorageManager> {
        every { getLocalSourceDirectory() } answers { mockk<UniFile>().takeIf { reachable } }
        every { getLocalNovelsDirectory() } answers { mockk<UniFile>().takeIf { reachable } }
    }

    private fun migration(): LocalSeriesLanguageMigration {
        val mangas = mockk<MangaRepository> {
            coEvery { getFavorites() } returns listOf(
                Manga.create().copy(id = 1L, source = LocalSource.ID),
                Manga.create().copy(id = 2L, source = 5L),
            )
        }
        val novels = mockk<NovelRepository> {
            coEvery { getFavorites() } returns listOf(
                Novel.create().copy(id = 3L, source = LocalNovelSource.ID, url = "Local"),
                Novel.create().copy(id = 4L, source = "plugin", url = "Online"),
            )
        }
        val update = mockk<UpdateMangaFromRemote> {
            coEvery { this@mockk.invoke(any<Manga>(), any(), any(), any(), any()) } answers {
                if (killedAt == firstArg<Manga>().id) throw CancellationException("killed")
                rereadManga += firstArg<Manga>().id
                Result.failure(Exception("not read in a test"))
            }
        }
        val localNovels = mockk<LocalNovelSource> {
            coEvery { parseNovel(any()) } answers {
                rereadNovels += firstArg<String>()
                mockk()
            }
        }
        return LocalSeriesLanguageMigration(mangas, novels, update, localNovels, storage, preferences)
    }

    private suspend fun upgrade() {
        val migration = migration()
        val _ = migration.invoke(MigrationContext(dryrun = false, previousVersion = 205))
        migration.readOwed()
    }

    /** A memory card out, or the folder's permission gone: each read would fail and the mark would clear on nothing. */
    @Test
    fun `a library whose local folder cannot be reached is read once it can`() = runTest {
        reachable = false
        upgrade()
        (rereadManga + rereadNovels).isEmpty() shouldBe true
        reachable = true

        migration().readOwed()

        rereadManga shouldBe listOf(1L)
        rereadNovels shouldBe listOf("Local")
    }

    /** The version is stored before the read ends, so nothing but the mark would bring it back. */
    @Test
    fun `a read the app was killed during runs again at the next launch, and then no more`() = runTest {
        killedAt = 1L
        runCatching { upgrade() }
        killedAt = null

        migration().readOwed()
        migration().readOwed()

        rereadManga shouldBe listOf(1L)
        rereadNovels shouldBe listOf("Local")
    }

    @Test
    fun `only local manga are read again`() = runTest {
        upgrade()

        rereadManga shouldBe listOf(1L)
    }

    @Test
    fun `only local novels are read again`() = runTest {
        upgrade()

        rereadNovels shouldBe listOf("Local")
    }
}
