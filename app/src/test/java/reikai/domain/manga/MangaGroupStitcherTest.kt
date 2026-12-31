package reikai.domain.manga

import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.online.NamespaceSource
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import reikai.domain.chapter.InMemoryChapterCopyMarks
import reikai.domain.library.ContentType
import reikai.domain.library.ReikaiLibraryPreferences
import reikai.domain.merge.MergeGroupRepository
import reikai.domain.merge.RankedMember
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.manga.interactor.GetMangaWithChapters
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.source.model.StubSource
import tachiyomi.domain.source.service.SourceManager

/** A gallery member's chapters never pair, so the reconcile must see that answer change as it sees a reorder. */
class MangaGroupStitcherTest {

    private fun gallerySource() = mockk<NamespaceSource> { every { lang } returns "all" }

    private val loaded = mutableMapOf<Long, Source>(200L to gallerySource())
    private val looked = mutableListOf<Long>()
    private val sourceManager = mockk<SourceManager> {
        coEvery { getOrStub(any()) } answers {
            val key = firstArg<Long>()
            looked += key
            loaded[key] ?: StubSource(key, "", "")
        }
    }
    private val repository = mockk<MergeGroupRepository> {
        val members = listOf(
            RankedMember(GROUP, 1L, 100L, false),
            RankedMember(GROUP, 2L, 200L, false),
            RankedMember(OTHER, 3L, 300L, false),
            RankedMember(OTHER, 4L, 400L, false),
        )
        coEvery { getRankedMangaMembers(any()) } answers {
            members.filter { it.groupId == (firstArg<Long?>() ?: it.groupId) }
        }
    }
    private val stitcher = MangaGroupStitcher(
        repository,
        mockk(),
        mockk(),
        sourceManager,
        ReikaiLibraryPreferences(InMemoryPreferenceStore()),
        InMemoryChapterCopyMarks(),
    )

    @Test
    fun `a member's source loading as a gallery source restamps its group`() = runTest {
        loaded.remove(200L)
        val absent = stitcher.rankings()[GROUP]

        loaded[200L] = gallerySource()

        stitcher.rankings()[GROUP] shouldNotBe absent
    }

    @Test
    fun `one group's stamp matches the one the whole reconcile reads`() = runTest {
        stitcher.ranking(GROUP) shouldBe stitcher.rankings()[GROUP]
    }

    @Test
    fun `checking one group classifies only its own members' sources`() = runTest {
        val _ = stitcher.ranking(GROUP)

        looked.sorted() shouldBe listOf(100L, 200L)
    }

    /** The kernel's own cases hand it gallery ids; this is the stitch finding them from the members' sources. */
    @Test
    fun `two gallery members' works numbered 1 stay apart in the stitch`() = runTest {
        val sourceManager = mockk<SourceManager> { coEvery { getOrStub(any()) } returns gallerySource() }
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
            InMemoryChapterCopyMarks(),
        )

        stitcher.stitch(GROUP).units.mapNotNull { it.unit }.distinct().size shouldBe 2
    }

    private companion object {
        const val GROUP = 7L
        const val OTHER = 8L
    }
}
