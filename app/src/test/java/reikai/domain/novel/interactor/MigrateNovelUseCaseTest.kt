package reikai.domain.novel.interactor

import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import reikai.data.novel.NovelChapterSyncRules
import reikai.domain.chapter.ChapterLanguage
import reikai.domain.chapter.InMemoryChapterCopyMarks
import reikai.domain.chapter.NoChapterNumberOverrides
import reikai.domain.chapter.NoChapterTombstones
import reikai.domain.chapter.noHiddenCarry
import reikai.domain.character.CarryCharacterSheet
import reikai.domain.character.FakeCharacterRepository
import reikai.domain.db.PassThroughTransactions
import reikai.domain.library.FakeLibraryHiddenRepository
import reikai.domain.library.HideSeries
import reikai.domain.migration.MigrationSwapEffects
import reikai.domain.migration.forMigration
import reikai.domain.migration.matchedSourceChapters
import reikai.domain.novel.NovelChapterRepository
import reikai.domain.novel.NovelMergeManager
import reikai.domain.novel.NovelRepository
import reikai.domain.novel.model.Novel
import reikai.domain.novel.model.NovelChapter
import reikai.domain.novel.model.NovelMigrationFlag
import reikai.domain.readinglog.NoReadingLog
import reikai.domain.readinglog.NoReadingPace
import reikai.domain.readinglog.NovelChapterPace
import reikai.domain.readinglog.ReadingActivity
import reikai.domain.readinglog.ReadingPaceRepository
import reikai.domain.translate.carryTranslation
import reikai.novel.download.NovelDownloadManager
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.library.service.LibraryPreferences
import kotlin.time.Instant

/**
 * What only the novel engine does. Every rule both engines share is pinned once, over both, by
 * MigrateEngineConformanceTest.
 */
class MigrateNovelUseCaseTest {

    private fun novel(id: Long) = Novel.create().copy(id = id)

    private fun useCase(
        novelChapterRepository: NovelChapterRepository,
        novelDownloadManager: NovelDownloadManager,
        readingPace: ReadingPaceRepository = NoReadingPace,
        periods: ReadingActivity = ReadingActivity(),
    ) = MigrateNovelUseCase(
        novelChapterRepository = novelChapterRepository,
        getNovelCategories = mockk(relaxed = true),
        novelMergeManager = mockk<NovelMergeManager>(relaxed = true) {
            coEvery { computeRelatedIds(any()) } returns longArrayOf(1L)
        },
        novelDownloadManagerProvider = { novelDownloadManager },
        updateNovel = mockk(relaxed = true),
        coverCache = mockk(relaxed = true),
        novelTrackRepository = mockk(relaxed = true),
        upsertNovelTrack = mockk { coEvery { awaitAll(any()) } returns true },
        sourceManager = mockk(relaxed = true),
        novelRepository = mockk<NovelRepository>(relaxed = true) { coEvery { updateAll(any()) } returns true },
        libraryPreferences = LibraryPreferences(InMemoryPreferenceStore()),
        transactions = PassThroughTransactions,
        swapEffects = MigrationSwapEffects(
            mangaCategories = mockk(relaxed = true),
            novelCategories = mockk(relaxed = true),
            mangaMerge = mockk(relaxed = true),
            novelMerge = mockk(relaxed = true),
            sourceTracker = mockk(relaxed = true),
            copyMarks = InMemoryChapterCopyMarks(),
            hiddenCarry = noHiddenCarry(),
        ),
        novelHistoryRepository = mockk(relaxed = true) {
            every { activity } returns periods
            coEvery { upsertAllNovelHistory(any()) } returns true
        },
        syncRules = NovelChapterSyncRules(
            NoChapterNumberOverrides,
            InMemoryChapterCopyMarks(),
            NoChapterTombstones,
            noHiddenCarry(),
        ),
        readingLog = NoReadingLog,
        readingPace = readingPace,
        hideSeries = HideSeries(FakeLibraryHiddenRepository(), mockk(relaxed = true), mockk(relaxed = true)),
        carryCustomInfo = mockk(relaxed = true),
        carryCharacterSheet = CarryCharacterSheet(FakeCharacterRepository()),
        carryTranslation = carryTranslation(),
    )

    @Test
    fun `remove-download flag drops the whole source entry, not its downloaded chapters`() = runTest {
        val repo = mockk<NovelChapterRepository>(relaxed = true) {
            coEvery { getByNovelId(1L) } returns listOf(chapter(1, 1.0), chapter(2, 2.0))
            coEvery { getByNovelId(2L) } returns listOf(chapter(10, 1.0).copy(novelId = 2L))
        }
        val downloadManager = mockk<NovelDownloadManager>(relaxed = true)

        useCase(novelChapterRepository = repo, novelDownloadManager = downloadManager)(
            novel(1),
            novel(2),
            setOf(NovelMigrationFlag.REMOVE_DOWNLOAD),
            replace = false,
            skipTargetRefresh = true,
        )

        // The whole entry, awaited. Per chapter it only reached what the disk cache already reported,
        // so anything still queued survived and kept downloading into the source just left behind.
        coVerify { downloadManager.awaitDeleteNovel(match { it.id == 1L }) }
        verify(exactly = 0) { downloadManager.deleteChapters(any()) }
    }

    @ParameterizedTest
    @CsvSource("false, 400", "true,")
    fun `a matched chapter keeps listening time unless history was cleared during the read`(
        clear: Boolean,
        expected: Long?,
    ) = runTest {
        val periods = ReadingActivity()
        val repo = mockk<NovelChapterRepository>(relaxed = true) {
            coEvery { getByNovelIds(listOf(1L), true) } returns mapOf(1L to listOf(chapter(1, 1.0, read = true)))
            coEvery { getByNovelId(2L) } returns listOf(chapter(10, 1.0))
            coEvery { updateAll(any()) } returns true
        }
        val kept = mutableListOf<Pair<Long, Long>>()
        val pace = object : ReadingPaceRepository by NoReadingPace {
            override suspend fun novelChapterPace(novelIds: List<Long>): List<NovelChapterPace> {
                if (clear) periods.clear {}
                return listOf(NovelChapterPace(novelId = 1, chapterId = 1, url = "u1", words = 2_000, listenedMs = 400))
            }

            override suspend fun keepListenedTime(chapterId: Long, ms: Long) {
                kept += chapterId to ms
            }
        }

        useCase(repo, mockk(relaxed = true), pace, periods)(
            novel(1),
            novel(2),
            setOf(NovelMigrationFlag.CHAPTER),
            replace = false,
            skipTargetRefresh = true,
        )

        kept shouldBe listOfNotNull(expected?.let { 10L to it })
    }

    private fun chapter(id: Long, number: Double, read: Boolean = false) = NovelChapter(
        id = id,
        novelId = 1L,
        url = "u$id",
        name = "Chapter $number",
        read = read,
        bookmark = false,
        lastTextProgress = 0,
        chapterNumber = number,
        sourceOrder = id,
        dateFetch = Instant.fromEpochMilliseconds(0),
        dateUpload = null,
        page = "",
    )

    @ParameterizedTest
    @CsvSource(
        "1,1,Matin,true",
        "1,-1,Chapter 1,true",
        "-1,1,Matin,false",
        "1,-1,Matin,false",
        ",1,Matin,false",
        "1,,Matin,false",
        "2,1,Matin,false",
        "1,1,Chapter 2,false",
    )
    fun `only source or written numbers align translated captions`(
        original: Double?,
        translated: Double?,
        caption: String,
        expected: Boolean,
    ) {
        val source = listOf(
            chapter(1, 1.0, read = true).copy(name = "Morning", rawChapterNumber = original),
            chapter(2, 2.0, read = true).copy(name = "Night", rawChapterNumber = 2.0),
        )
        val target = listOf(
            chapter(11, 1.0).copy(name = caption, rawChapterNumber = translated),
            chapter(12, 2.0).copy(name = "Nuit", rawChapterNumber = 2.0),
        )

        val matches = matchedSourceChapters(
            source.map { it.forMigration(ChapterLanguage("en")) },
            target.map { it.forMigration(ChapterLanguage("fr")) },
        )
        val carried = computeChapterMigration(matches, target)
        carried.any { it.id == 11L && it.read } shouldBe expected
        carried.any { it.id == 12L && it.read } shouldBe true
    }

    /** As above for manga, which kept no number of the source's own, so a move between languages lost these reads. */
    @ParameterizedTest
    @CsvSource(
        "1,1,Matin,true",
        "1,-1,Chapter 1,true",
        "-1,1,Matin,false",
        ",1,Matin,false",
        "1,,Matin,false",
        "2,1,Matin,false",
        "1,1,Chapter 2,false",
    )
    fun `manga aligns translated captions by the same numbers`(
        original: Double?,
        translated: Double?,
        caption: String,
        expected: Boolean,
    ) {
        fun chapter(id: Long, number: Double, name: String, supplied: Double?) = Chapter.create()
            .copy(id = id, url = "/$id", name = name, chapterNumber = number, suppliedNumber = supplied)

        val matches = matchedSourceChapters(
            listOf(chapter(1, 1.0, "Morning", original), chapter(2, 2.0, "Night", 2.0))
                .map { it.copy(read = true).forMigration(ChapterLanguage("en")) },
            listOf(chapter(11, 1.0, caption, translated), chapter(12, 2.0, "Nuit", 2.0))
                .map { it.forMigration(ChapterLanguage("fr")) },
        )

        matches.filter { it.read }.map { it.to.id } shouldBe listOfNotNull(11L.takeIf { expected }, 12L)
    }

    @Test
    fun `a target chapter whose state already matches is not returned`() {
        // The novel carry writes only what changes, where manga's rewrites every target chapter.
        val current = listOf(chapter(1, 1.0, read = false))
        val target = listOf(chapter(10, 1.0, read = false))

        val language = ChapterLanguage(null)
        val matches = matchedSourceChapters(
            current.map { it.forMigration(language) },
            target.map { it.forMigration(language) },
        )
        computeChapterMigration(matches, target).shouldContainExactlyInAnyOrder(emptyList())
    }
}
