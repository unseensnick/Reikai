package reikai.domain.manga

import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.online.NamespaceSource
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import reikai.domain.library.ContentType
import reikai.domain.library.ReikaiLibraryPreferences
import reikai.domain.merge.MergeGroupRepository
import reikai.domain.merge.RankedMember
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.manga.interactor.GetMangaWithChapters
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.source.service.SourceManager

/** A gallery member's chapters never pair, so the reconcile must see that answer change as it sees a reorder. */
class MangaGroupStitcherTest {

    @Test
    fun `a member's source loading as a gallery source restamps its group`() = runTest {
        val loaded = mutableMapOf<Long, Source>()
        val sourceManager = mockk<SourceManager> { coEvery { get(any<Long>()) } answers { loaded[firstArg()] } }
        val repository = mockk<MergeGroupRepository> {
            coEvery { getRankedMangaMembers() } returns
                listOf(RankedMember(GROUP, 1L, 100L, false), RankedMember(GROUP, 2L, 200L, false))
        }
        val stitcher = MangaGroupStitcher(
            repository,
            mockk(),
            mockk(),
            sourceManager,
            ReikaiLibraryPreferences(InMemoryPreferenceStore()),
        )
        val absent = stitcher.rankings()[GROUP]

        loaded[200L] = mockk<NamespaceSource>()

        stitcher.rankings()[GROUP] shouldNotBe absent
    }

    /** The kernel's own cases hand it gallery ids; this is the stitch finding them from the members' sources. */
    @Test
    fun `two gallery members' works numbered 1 stay apart in the stitch`() = runTest {
        val sourceManager = mockk<SourceManager> { coEvery { get(any<Long>()) } returns mockk<NamespaceSource>() }
        val repository = mockk<MergeGroupRepository> {
            coEvery { getFavoriteMembers(ContentType.MANGA, GROUP) } returns listOf(1L, 2L)
        }
        val chapters = mockk<GetMangaWithChapters> {
            listOf(1L to 100L, 2L to 200L).forEach { (member, source) ->
                coEvery { awaitManga(member) } returns Manga.create().copy(id = member, source = source)
                coEvery { awaitChapters(member, any()) } returns listOf(
                    Chapter.create().copy(id = member * 10, mangaId = member, name = "Gallery", chapterNumber = 1.0),
                )
            }
        }
        val mergeManager = mockk<MangaMergeManager> { coEvery { overrideRankingMemberIds(any()) } returns emptyList() }
        val stitcher = MangaGroupStitcher(
            repository,
            chapters,
            mergeManager,
            sourceManager,
            ReikaiLibraryPreferences(InMemoryPreferenceStore()),
        )

        stitcher.stitch(GROUP).units.mapNotNull { it.unit }.distinct().size shouldBe 2
    }

    private companion object {
        const val GROUP = 7L
    }
}
