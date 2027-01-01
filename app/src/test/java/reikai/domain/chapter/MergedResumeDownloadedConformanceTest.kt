package reikai.domain.chapter

import eu.kanade.domain.manga.model.downloadedFilter
import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.util.chapter.getNextUnread
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import reikai.data.novel.update.NovelUpdateWorker
import reikai.domain.category.RecentsSurface
import reikai.domain.entry.EntryId
import reikai.domain.library.ReikaiLibraryPreferences
import reikai.domain.manga.MergedChapterProvider
import reikai.domain.merge.ChapterUnit
import reikai.domain.merge.renderStoredStitch
import reikai.domain.novel.NovelChapterRepository
import reikai.domain.novel.NovelChapterSettings
import reikai.domain.novel.NovelMergeManager
import reikai.domain.novel.NovelMergedChapterProvider
import reikai.domain.novel.NovelPreferences
import reikai.domain.novel.NovelRepository
import reikai.domain.novel.downloadedChapterIds
import reikai.domain.novel.interactor.GetNextNovelChapter
import reikai.domain.novel.model.Novel
import reikai.domain.novel.model.NovelChapter
import reikai.novel.download.NovelDownloadCache
import reikai.presentation.recents.NovelRecentsAdapter
import reikai.presentation.recents.RecentsItem
import reikai.presentation.recents.RecentsLane
import reikai.util.byIdsFromById
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.core.common.preference.TriState
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.manga.model.Manga
import kotlin.time.Instant

/**
 * The library continue button over both content types, and a newly added novel's row in Recents, under a Downloaded filter, on a merged series of
 * two sources where chapter 1's only copy on disk is the second source's. The reader opens that copy
 * (CopyToOpen), so the button must resume there rather than pass chapter 1 over as not downloaded.
 */
class MergedResumeDownloadedConformanceTest {

    @BeforeEach
    fun setUp() {
        mockkStatic(DOWNLOADED_FILTER_FILE)
        every { any<Manga>().downloadedFilter(any()) } returns TriState.ENABLED_IS
        // The adapter watches the update job as it is built.
        mockkObject(NovelUpdateWorker.Companion)
        every { NovelUpdateWorker.isRunningFlow(any()) } returns emptyFlow()
    }

    @AfterEach
    fun tearDown() {
        unmockkStatic(DOWNLOADED_FILTER_FILE)
        unmockkObject(NovelUpdateWorker.Companion)
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("cases")
    fun `continue resumes a chapter whose only copy on disk is another source's`(case: ResumeCase) =
        runTest {
            case.resume(emptySet(), false) shouldBe 1L
        }

    /** Source 7 leads. The other copy was there when its copy was hidden, so the user could see it. */
    @ParameterizedTest(name = "{0}")
    @MethodSource("cases")
    fun `continue opens a chapter the user saw though its row leads with a hidden copy`(case: ResumeCase) = runTest {
        case.resume(setOf("7|u1"), false) shouldBe 1L
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("cases")
    fun `continue passes over a chapter whose every copy is hidden`(case: ResumeCase) = runTest {
        case.resume(setOf("7|u1", "8|u21"), false) shouldBe 2L
    }

    companion object {
        private val HIDDEN_AT = Instant.fromEpochMilliseconds(1L)
        private const val DOWNLOADED_FILTER_FILE = "eu.kanade.domain.manga.model.MangaKt"

        // Chapter 1: leading copy 1 (not on disk), sibling copy 21 (on disk). Chapter 2: leading copy 2 only (on disk).
        private val stitch = listOf(ChapterUnit(1L, 0, 0), ChapterUnit(21L, 0, 1), ChapterUnit(2L, 1, 0))
        private val onDisk = setOf(2L, 21L)

        private val manga = ResumeCase("manga") { hidden, _ ->
            val leading = Manga.create().copy(id = 1L, source = 7L, title = "Leading")
            val other = Manga.create().copy(id = 2L, source = 8L, title = "Other")
            fun chapter(id: Long, owner: Manga, number: Double) = Chapter.create().copy(
                id = id,
                mangaId = owner.id,
                url = "u$id",
                name = "$id",
                chapterNumber = number,
                sourceOrder = 10L - number.toLong(),
            )
            val pooled = listOf(chapter(1L, leading, 1.0), chapter(2L, leading, 2.0), chapter(21L, other, 1.0))
            val group = MergedChapterProvider.Group(
                mangaById = mapOf(1L to leading, 2L to other),
                chapters = renderStoredStitch(pooled, stitch) { it.id },
                sourceNameByMangaId = emptyMap(),
                stitch = stitch,
                pooledChapters = pooled,
            )
            // A copy is on disk only in its own source's folder, as the download cache answers it.
            val folders = mapOf(leading to onDisk, other to onDisk)
            val downloadManager = mockk<DownloadManager> {
                every { getDownloadedChapterIds(any(), any()) } answers {
                    val inFolder = folders[secondArg<Manga>()].orEmpty()
                    firstArg<List<Chapter>>().map { it.id }.filterTo(HashSet()) { it in inFolder }
                }
            }
            // As MangaLibraryRows.nextUnreadChapter calls it.
            group.chapters.getNextUnread(
                manga = leading,
                downloadedOnly = false,
                downloadManager,
                group,
                emptySet<String>().hiding(hidden, HIDDEN_AT),
            )?.id
        }

        private val novel = ResumeCase("novel") { hidden, _ ->
            val cache = novelsOnDisk()
            nextNovelChapter(novelRepository(), hidden)
                .awaitFirstUnreadInGroup(1L, downloadedOnly = true, downloadedIds = cache::downloadedChapterIds)?.id
        }

        private val novelRecents = ResumeCase("novel added to Recents") { hidden, _ ->
            val added = RecentsItem(EntryId.Novel(1L), HIDDEN_AT, RecentsLane.Added, payload = Unit)
            NovelRecentsAdapter(
                updatesModel = null,
                historyModel = null,
                surface = RecentsSurface.RECENTS,
                sourcePreferences = mockk(relaxed = true),
                recentlyAdded = mockk(relaxed = true),
                getCustomNovelInfo = mockk(relaxed = true),
                recentsUnread = mockk(relaxed = true),
                getNextNovelChapter = nextNovelChapter(novelRepository(), hidden),
                novelPreferences = NovelPreferences(InMemoryPreferenceStore()),
                novelRepository = novelRepository(),
                reikaiLibraryPreferences = ReikaiLibraryPreferences(InMemoryPreferenceStore()),
                mergeManager = mockk(relaxed = true),
                mergeGroups = mockk(relaxed = true),
                mergedChapterUnits = mockk(relaxed = true),
                novelLibraryAdder = mockk(relaxed = true),
                novelDownloadManagerProvider = { mockk() },
                novelDownloadCacheProvider = { novelsOnDisk() },
                sourceManager = mockk(relaxed = true),
                application = mockk(relaxed = true),
                chapterActions = mockk(relaxed = true),
            ).targetChapter(added)?.chapterId
        }

        private fun novelRepository() = mockk<NovelRepository> {
            byIdsFromById()

            coEvery { getById(any()) } answers
                { Novel.create().copy(id = firstArg(), source = "${firstArg<Long>() + 6}") }
        }

        // A copy is on disk only under its own novel's folder, as the index answers it.
        private fun novelsOnDisk() = mockk<NovelDownloadCache> {
            every { downloadedChapterIds(any<Novel>(), any()) } answers {
                val owner = firstArg<Novel>()
                secondArg<List<NovelChapter>>().filter { it.novelId == owner.id && it.id in onDisk }
                    .mapTo(HashSet()) { it.id }
            }
        }

        private fun nextNovelChapter(novelRepository: NovelRepository, hidden: Set<String>): GetNextNovelChapter {
            fun chapter(id: Long, novelId: Long, number: Double) = NovelChapter(
                id = id,
                novelId = novelId,
                url = "u$id",
                name = "Ch $id",
                read = false,
                bookmark = false,
                lastTextProgress = 0L,
                chapterNumber = number,
                sourceOrder = number.toLong(),
                dateFetch = Instant.fromEpochMilliseconds(0L),
                dateUpload = null,
                page = "",
            )
            val chapterRepository = mockk<NovelChapterRepository> {
                coEvery { getByNovelId(1L, true) } returns listOf(chapter(1L, 1L, 1.0), chapter(2L, 1L, 2.0))
                coEvery { getByNovelId(2L, true) } returns listOf(chapter(21L, 2L, 1.0))
            }
            val mergeManager = mockk<NovelMergeManager> {
                coEvery { computeRelatedIds(any()) } returns
                    longArrayOf(1L, 2L)
            }
            val render = NovelMergedChapterProvider(mockk(), mockk(), mockk(), mockk(), mockk())
            val mergedChapterProvider = mockk<NovelMergedChapterProvider> {
                coEvery { stitchOf(any()) } returns stitch
                every { merged(any(), any()) } answers { render.merged(firstArg(), secondArg()) }
            }
            return GetNextNovelChapter(
                chapterRepository,
                novelRepository,
                NovelPreferences(
                    InMemoryPreferenceStore(
                        sequenceOf(
                            InMemoryPreferenceStore.InMemoryPreference(
                                "novel_hidden_chapters",
                                emptySet<String>().hiding(hidden, HIDDEN_AT),
                                emptySet(),
                            ),
                        ),
                    ),
                ),
                mergeManager,
                mergedChapterProvider,
                NovelChapterSettings(novelRepository),
                mockk(),
            )
        }

        @JvmStatic
        fun cases() = listOf(manga, novel, novelRecents)
    }
}
