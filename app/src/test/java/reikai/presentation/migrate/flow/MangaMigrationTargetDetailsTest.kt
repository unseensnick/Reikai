package reikai.presentation.migrate.flow

import eu.kanade.tachiyomi.source.online.HttpSource
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import mihon.domain.source.interactor.UpdateMangaFromRemote
import org.junit.jupiter.api.Test
import tachiyomi.domain.chapter.interactor.GetChaptersByMangaId
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.manga.interactor.GetManga
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.source.service.SourceManager
import java.io.IOException

/**
 * A search result carries a cover but no author, description or genres, and a suggestion's chapters are
 * fetched while it is ranked, so the target's details are asked for when it is resolved. Novels need no
 * twin: every novel refresh parses the details with the chapters.
 */
class MangaMigrationTargetDetailsTest {

    private var detailFetches = 0
    private var fetchedByHand = false

    @Test
    fun `a suggestion whose chapters are stored still gets its details`() = runTest {
        resolve(initialized = false, storedChapters = 3)

        detailFetches shouldBe 1
    }

    @Test
    fun `a pick with nothing stored gets its details`() = runTest {
        resolve(initialized = false, storedChapters = 0)

        detailFetches shouldBe 1
    }

    @Test
    fun `a target that has its details is not asked for them again`() = runTest {
        resolve(initialized = true, storedChapters = 3)

        detailFetches shouldBe 0
    }

    @Test
    fun `a target that got its details since it was suggested is not asked for them again`() = runTest {
        resolve(initialized = false, storedChapters = 3, initializedSince = true)

        detailFetches shouldBe 0
    }

    @Test
    fun `a target with its details but no cover is asked for them`() = runTest {
        resolve(initialized = true, storedChapters = 3, cover = null)

        detailFetches shouldBe 1
    }

    /** A manual refresh drops the cached cover even when it has not changed. */
    @Test
    fun `the details are not asked for as a manual refresh`() = runTest {
        resolve(initialized = false, storedChapters = 3)

        fetchedByHand shouldBe false
    }

    @Test
    fun `a target whose details cannot be fetched still resolves`() = runTest {
        resolve(initialized = false, storedChapters = 3)?.candidate?.chapterCount shouldBe 3
    }

    private suspend fun resolve(
        initialized: Boolean,
        storedChapters: Int,
        cover: String? = "cover",
        initializedSince: Boolean = initialized,
    ): ResolvedTarget? {
        val target = Manga.create().copy(
            id = 1L,
            source = 2L,
            url = "/target",
            title = "Target",
            thumbnailUrl = cover,
            initialized = initialized,
        )
        val updateMangaFromRemote = mockk<UpdateMangaFromRemote>()
        coEvery { updateMangaFromRemote(any<Manga>(), any(), any(), any(), any()) } answers {
            if (secondArg()) detailFetches++
            fetchedByHand = fetchedByHand || arg(3)
            Result.failure(IOException("offline"))
        }
        val adapter = MangaMigrationFlowAdapter(
            sourceManager = mockk<SourceManager> { coEvery { get(2L) } returns mockk<HttpSource>(relaxed = true) },
            sourcePreferences = mockk(relaxed = true),
            getManga = mockk<GetManga> {
                coEvery { await(1L) } returnsMany listOf(target, target.copy(initialized = initializedSince))
            },
            getChaptersByMangaId = mockk<GetChaptersByMangaId> {
                coEvery { await(any(), any()) } returns
                    List(storedChapters) { Chapter.create().copy(id = it + 1L, chapterNumber = it + 1.0) }
            },
            getChapterSummaryByMangaId = mockk(relaxed = true),
            networkToLocalManga = mockk(relaxed = true),
            coverCache = mockk(relaxed = true),
            characters = mockk(),
            carryTranslation = mockk(),
            downloadManager = mockk(relaxed = true),
            migrateManga = mockk(relaxed = true),
            mergeManager = mockk(relaxed = true),
            getFavorites = mockk(relaxed = true),
            updateMangaFromRemote = updateMangaFromRemote,
            getEntryCustomInfo = mockk(),
        )
        return adapter.resolve(adapter.storedCandidate(1L) ?: error("the target is stored"))
    }
}
