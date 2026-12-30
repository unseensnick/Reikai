package reikai.presentation.reader

import android.os.SystemClock
import eu.kanade.presentation.manga.components.ChapterDownloadAction
import eu.kanade.tachiyomi.data.download.model.Download
import eu.kanade.tachiyomi.ui.reader.ReaderViewModel
import eu.kanade.tachiyomi.ui.reader.loader.DownloadPageLoader
import eu.kanade.tachiyomi.ui.reader.loader.PageLoader
import eu.kanade.tachiyomi.ui.reader.model.ReaderChapter
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import reikai.domain.chapter.hiding
import reikai.domain.manga.MergedChapterProvider
import reikai.domain.merge.ChapterUnit
import reikai.domain.merge.renderStoredStitch
import reikai.domain.reader.ChapterProgress
import reikai.util.resetVirtualDispatchers
import reikai.util.virtualDispatchers
import tachiyomi.domain.chapter.model.Chapter
import java.io.IOException
import kotlin.time.Instant

/**
 * Which copy of a merged chapter the reader reads, pinned once over both readers. Each group has two
 * sources, the leading one never on disk here: opening, stepping and Downloaded only must all reach
 * the other source's copy on disk rather than the leading copy online.
 */
class MergedCopyToOpenConformanceTest {

    @BeforeEach
    fun setUp() {
        virtualDispatchers()
    }

    @AfterEach
    fun tearDown() = resetVirtualDispatchers()

    @ParameterizedTest(name = "{0}")
    @MethodSource("probes")
    fun `opening a chapter reads another source's copy on disk`(probe: MergedCopyProbe) = runTest {
        probe.opensTheCopyOnDisk(this) shouldBe true
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("probes")
    fun `another source's copy opens at the place saved on that copy`(probe: MergedCopyProbe) = runTest {
        probe.opensAtTheCopysOwnPlace(this) shouldBe true
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("probes")
    fun `the next chapter is another source's copy on disk`(probe: MergedCopyProbe) = runTest {
        probe.nextIsTheCopyOnDisk(this, downloadedOnly = false) shouldBe true
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("probes")
    fun `with Downloaded only the next chapter is another source's copy on disk`(probe: MergedCopyProbe) =
        runTest {
            probe.nextIsTheCopyOnDisk(this, downloadedOnly = true) shouldBe true
        }

    @ParameterizedTest(name = "{0}")
    @MethodSource("probes")
    fun `a hidden chapter is stepped over though its copy on disk is another source's`(probe: MergedCopyProbe) =
        runTest {
            probe.hiddenNextIsSteppedOver(this, at = null) shouldBe true
        }

    @ParameterizedTest(name = "{0}")
    @MethodSource("probes")
    fun `a chapter the user saw is not stepped over though its row leads with a hidden copy`(probe: MergedCopyProbe) =
        runTest {
            probe.hiddenNextIsSteppedOver(this, at = Instant.fromEpochMilliseconds(1L)) shouldBe false
        }

    @ParameterizedTest(name = "{0}")
    @MethodSource("probes")
    fun `under one source's chip a hidden copy is stepped over though the user saw another`(probe: MergedCopyProbe) =
        runTest {
            val at = Instant.fromEpochMilliseconds(1L)
            probe.hiddenNextIsSteppedOver(this, at, sourceScoped = true) shouldBe true
        }

    @ParameterizedTest(name = "{0}")
    @MethodSource("probes")
    fun `in source scope the sheet does not count another source's copy as downloaded`(probe: MergedCopyProbe) =
        runTest {
            probe.sheetShowsDownloaded(this, sourceScoped = true) shouldBe false
        }

    @ParameterizedTest(name = "{0}")
    @MethodSource("probes")
    fun `in group scope the sheet counts another source's copy as downloaded`(probe: MergedCopyProbe) = runTest {
        probe.sheetShowsDownloaded(this, sourceScoped = false) shouldBe true
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("probes")
    fun `in source scope a sheet delete leaves another source's copy`(probe: MergedCopyProbe) = runTest {
        probe.sheetDeleted(this, sourceScoped = true) shouldBe (true to false)
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("probes")
    fun `in group scope a sheet delete removes another source's copy too`(probe: MergedCopyProbe) = runTest {
        probe.sheetDeleted(this, sourceScoped = false) shouldBe (true to true)
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("probes")
    fun `a filtered copy gives the visible chapter no marks and escapes a sheet delete`(probe: MergedCopyProbe) =
        runTest {
            val result = probe.excludedSibling(this)
            result.row.downloadState shouldBe Download.State.NOT_DOWNLOADED
            result.row.bookmark shouldBe false
            result.toolbarBookmark shouldBe false
            result.deleted shouldBe setOf(result.row.id)
        }

    // Manga only: the novel reader already walks the list it pages (NovelReaderViewModel.maybeDownloadAhead).
    @org.junit.jupiter.api.Test
    fun `manga download-ahead queues the copy the reader will open`() = runTest {
        MangaCopyProbe().downloadAheadQueues() shouldBe setOf(13L, 24L)
    }

    // The next chapter is itself another source's copy on disk (23): the walk still starts from it.
    @org.junit.jupiter.api.Test
    fun `manga download-ahead walks on from a next chapter that is another source's copy`() = runTest {
        MangaCopyProbe().downloadAheadQueues(onDisk = setOf(22L, 23L, 24L)) shouldBe setOf(23L, 24L)
    }

    // Manga only: a novel chapter is one request, with no streamed page loader to trade for the copy on disk.
    @org.junit.jupiter.api.Test
    fun `manga preload finds a neighbour downloaded under its own source`() = runTest {
        MangaCopyProbe().preloadFindsOnDisk() shouldBe true
    }

    // What queueing does with a failed chapter is the engines' rule (ChapterDownloadActionsConformanceTest).
    @org.junit.jupiter.api.Test
    fun `manga sheet download queues the row's own chapter`() = runTest {
        MangaCopyProbe().sheetStartQueues() shouldBe setOf(12L)
    }

    companion object {
        @JvmStatic
        fun probes() = listOf(MangaCopyProbe(), NovelCopyProbe())
    }
}

data class ExcludedSiblingResult(
    val row: ReaderChapterRow,
    val toolbarBookmark: Boolean,
    val deleted: Set<Long>,
)

/** One content type's reader, opened on a merged chapter whose leading copy is not on disk. */
interface MergedCopyProbe {

    /** Only the excluded translation group has a bookmarked copy on disk. */
    suspend fun excludedSibling(scope: TestScope): ExcludedSiblingResult

    /** Chapter 6 has only the second source's copy on disk: whether opening the leading copy reads it. */
    suspend fun opensTheCopyOnDisk(scope: TestScope): Boolean

    /** Both copies of chapter 6 are half read and the second is on disk: whether it opens where it was left. */
    suspend fun opensAtTheCopysOwnPlace(scope: TestScope): Boolean

    /** Chapter 7 has only the second source's copy on disk, chapter 6 none: whether the step from the
     *  leading copy of chapter 6 lands on it. */
    suspend fun nextIsTheCopyOnDisk(scope: TestScope, downloadedOnly: Boolean): Boolean

    /** Whether paging passes chapter 7, whose leading copy alone the user hid [at] a time, or with none stored. */
    suspend fun hiddenNextIsSteppedOver(scope: TestScope, at: Instant?, sourceScoped: Boolean = false): Boolean

    /** Chapter 6 has only the second source's copy on disk: whether the chapter sheet, opened on the
     *  leading copy in [sourceScoped], shows that row as downloaded. */
    suspend fun sheetShowsDownloaded(scope: TestScope, sourceScoped: Boolean): Boolean

    /** Deleting chapter 6's download from the sheet, opened on the leading copy in [sourceScoped]: whether
     *  the delete removes the row's own copy, and whether it reaches the second source's copy. */
    suspend fun sheetDeleted(scope: TestScope, sourceScoped: Boolean): Pair<Boolean, Boolean>
}

/**
 * A real [ReaderViewModel] over [MangaReaderViewModelHarness]. Two sources carry chapters 5 to 8, newest
 * first as a manga source lists them, stitched unit by unit, and the leading copy of chapter 6 is opened.
 */
class MangaCopyProbe : MergedCopyProbe {

    override fun toString() = "manga"

    override suspend fun opensAtTheCopysOwnPlace(scope: TestScope): Boolean =
        open(
            onDisk = setOf(22L),
            downloadedOnly = false,
            prepare = {
                savePage(12L, 3)
                savePage(22L, 7)
            },
        ) { model, state, _ ->
            val opened = state.viewerChapters!!.currChapter
            scope.advanceUntilIdle()
            val firstPage = opened.requestedPage
            model.onPageSelected(loadedPages(opened, 10)[firstPage])
            scope.advanceUntilIdle()
            opened.chapter.id == 22L && firstPage == 7 &&
                stored(12L).lastPageRead == 3 && stored(22L).lastPageRead == 7
        }

    override suspend fun opensTheCopyOnDisk(scope: TestScope): Boolean {
        val state = open(onDisk = setOf(22L), downloadedOnly = false)
        return state.viewerChapters?.currChapter?.chapter?.id == 22L
    }

    override suspend fun nextIsTheCopyOnDisk(scope: TestScope, downloadedOnly: Boolean): Boolean {
        val state = open(onDisk = setOf(23L), downloadedOnly = downloadedOnly)
        return state.viewerChapters?.nextChapter?.chapter?.id == 23L
    }

    override suspend fun hiddenNextIsSteppedOver(scope: TestScope, at: Instant?, sourceScoped: Boolean): Boolean =
        open(
            onDisk = setOf(23L),
            downloadedOnly = false,
            sourceScoped = sourceScoped,
            hidden = emptySet<String>().hiding(setOf("100|/13"), at),
        ) { _, state, _ ->
            state.viewerChapters?.nextChapter?.chapter?.id == 14L
        }

    override suspend fun sheetShowsDownloaded(scope: TestScope, sourceScoped: Boolean): Boolean =
        open(onDisk = setOf(22L), downloadedOnly = false, sourceScoped = sourceScoped) { model, _, _ ->
            sheetRows(model).single { it.id == 12L || it.id == 22L }.downloadState == Download.State.DOWNLOADED
        }

    /**
     * Chapter 6 opens as the second source's copy on disk, chapter 7's leading copy is on disk, and
     * chapter 8 only as the second source's copy. Reading into chapter 6 queues download-ahead: the ids
     * it hands the download manager. Chapter 8 must be the copy on disk (24), the one the reader pages
     * to, never the leading copy (14) it would fetch again.
     */
    suspend fun downloadAheadQueues(onDisk: Set<Long> = setOf(22L, 13L, 24L)): Set<Long> {
        val queued = java.util.concurrent.ConcurrentHashMap.newKeySet<Long>()
        return open(
            onDisk = onDisk,
            downloadedOnly = false,
            sourceScoped = false,
            downloadAhead = 2,
            onDownload = { chapters -> chapters.forEach { queued += it.id } },
        ) { model, state, _ ->
            val current = state.viewerChapters!!.currChapter
            val pages = loadedPages(current, 2)
            // Download-ahead only runs while the chapter being read is itself read from disk.
            current.pageLoader = mockk<DownloadPageLoader>(relaxed = true)
            settle(model) { model.onPageSelected(pages[1]) }
            queued.toSet()
        }
    }

    /**
     * Chapter 7 is on disk only as the second source's copy, which the reader pages to, and its streamed
     * load failed: whether preloading it asks that source's folder and so readies it to load from disk.
     */
    suspend fun preloadFindsOnDisk(): Boolean =
        open(onDisk = setOf(23L), downloadedOnly = false, sourceScoped = false) { model, state, _ ->
            val next = state.viewerChapters!!.nextChapter!!
            next.pageLoader = mockk<PageLoader>(relaxed = true) { every { isLocal } returns false }
            next.state = ReaderChapter.State.Error(IOException("no connection"))
            // The retry cooldown reads the uptime clock, which an Android stub cannot answer on the JVM.
            mockkStatic(SystemClock::class)
            try {
                every { SystemClock.elapsedRealtime() } returns 0L
                model.preload(next, userAsked = true)
            } finally {
                unmockkStatic(SystemClock::class)
            }
            next.state == ReaderChapter.State.Wait
        }

    /** Tapping chapter 6's download indicator on the sheet raises START: the ids handed to the downloader. */
    suspend fun sheetStartQueues(): Set<Long> {
        val queued = java.util.concurrent.ConcurrentHashMap.newKeySet<Long>()
        return open(
            onDisk = emptySet(),
            downloadedOnly = false,
            sourceScoped = false,
            onDownload = { chapters -> chapters.forEach { queued += it.id } },
        ) { model, _, group ->
            settle(model) {
                model.handleChapterDownload(
                    listOf(
                        group.pooledChapters.first {
                            it.id == 12L
                        },
                    ),
                    ChapterDownloadAction.START,
                )
            }
            queued.toSet()
        }
    }

    override suspend fun sheetDeleted(scope: TestScope, sourceScoped: Boolean): Pair<Boolean, Boolean> {
        val deleted = java.util.concurrent.ConcurrentHashMap.newKeySet<Long>()
        return open(
            onDisk = setOf(12L, 22L),
            downloadedOnly = false,
            sourceScoped = sourceScoped,
            onDelete = { chapters -> chapters.forEach { deleted += it.id } },
        ) { model, _, group ->
            settle(model) {
                model.handleChapterDownload(
                    listOf(
                        group.pooledChapters.first {
                            it.id == 12L
                        },
                    ),
                    ChapterDownloadAction.DELETE,
                )
            }
            (12L in deleted) to (22L in deleted)
        }
    }

    override suspend fun excludedSibling(scope: TestScope): ExcludedSiblingResult {
        val deleted = java.util.concurrent.ConcurrentHashMap.newKeySet<Long>()
        return open(
            onDisk = setOf(22L),
            downloadedOnly = false,
            prepare = { excludeBookmarked(OTHER, 22L, "Team") },
            onDelete = { chapters -> chapters.forEach { deleted += it.id } },
        ) { model, state, group ->
            val row = sheetRows(model).single { it.id == 12L }
            val picked = group.pooledChapters.single { it.id == row.id }
            settle(model) { model.handleChapterDownload(listOf(picked), ChapterDownloadAction.DELETE) }
            ExcludedSiblingResult(row, state.bookmarked, deleted.toSet())
        }
    }

    private suspend fun open(onDisk: Set<Long>, downloadedOnly: Boolean): ReaderViewModel.State =
        open(onDisk, downloadedOnly, sourceScoped = false) { _, state, _ -> state }

    /** Seeds both sources, opens the leading copy of chapter 6, then asks [probe]. */
    private suspend fun <T> open(
        onDisk: Set<Long>,
        downloadedOnly: Boolean,
        sourceScoped: Boolean = false,
        downloadAhead: Int = 0,
        hidden: Set<String> = emptySet(),
        prepare: suspend MangaReaderViewModelHarness.() -> Unit = {},
        onDownload: (List<Chapter>) -> Unit = {},
        onDelete: (List<Chapter>) -> Unit = {},
        probe: suspend MangaReaderViewModelHarness.(
            ReaderViewModel,
            ReaderViewModel.State,
            MergedChapterProvider.Group,
        ) -> T,
    ): T = MangaReaderViewModelHarness.create().use { harness ->
        val leading = harness.manga(LEADING, source = 100L, title = "Leading")
        val other = harness.manga(OTHER, source = 200L, title = "Other")
        val numbers = listOf(8.0, 7.0, 6.0, 5.0)
        val leadingChapters = listOf(14L, 13L, 12L, 11L).zip(numbers) { id, number ->
            harness.chapter(id, leading, number)
        }
        val otherChapters = listOf(24L, 23L, 22L, 21L).zip(numbers) { id, number ->
            harness.chapter(id, other, number, scanlator = "Team")
        }
        harness.prepare()
        val stitch = leadingChapters.indices.flatMap { unit ->
            listOf(
                ChapterUnit(chapterId = leadingChapters[unit].id, unit = unit, copyOrder = 0),
                ChapterUnit(chapterId = otherChapters[unit].id, unit = unit, copyOrder = 1),
            )
        }
        val pooled = leadingChapters + harness.listedChapters(other.id)
        val group = MergedChapterProvider.Group(
            mangaById = mapOf(leading.id to leading, other.id to other),
            chapters = renderStoredStitch(pooled, stitch) { it.id }
                .mapIndexed { index, chapter -> chapter.copy(sourceOrder = index.toLong()) },
            sourceNameByMangaId = mapOf(leading.id to "Leading", other.id to "Other"),
            stitch = stitch,
            pooledChapters = pooled,
        )
        harness.open(
            leading,
            chapterId = 12L,
            group = group,
            preferences = mapOf("auto_download_while_reading" to downloadAhead, "manga_hidden_chapters" to hidden),
            onDisk = onDisk,
            downloadedOnly = downloadedOnly,
            sourceScoped = sourceScoped,
            onDownload = onDownload,
            onDelete = onDelete,
        ) { model, state -> harness.probe(model, state, group) }
    }

    private companion object {
        const val LEADING = 1L
        const val OTHER = 2L
    }
}

/** A real [NovelReaderViewModel] over [NovelReaderViewModelHarness]. */
class NovelCopyProbe : MergedCopyProbe {

    override fun toString() = "novel"

    override suspend fun opensAtTheCopysOwnPlace(scope: TestScope): Boolean =
        NovelReaderViewModelHarness.create(scope.testScheduler).use { harness ->
            val leading = harness.novel(harness.source("alpha"))
            val other = harness.novel(harness.source("beta"))
            val named = harness.chapter(leading, 6.0, progressPercent = 30)
            val copy = harness.chapter(other, 6.0, progressPercent = 70)
            harness.download(copy, "<p>Other</p>")
            harness.merge(leading, other)
            val model = harness.open(leading, named.id)
            scope.advanceUntilIdle()
            val opened = model.chapter.value
            model.rendererLanded(model.window.value.generation)
            model.saveProgress(copy.id, ChapterProgress.Percent(7000))
            scope.advanceUntilIdle()
            opened?.chapterId == copy.id && opened.progress == ChapterProgress.Percent(7000) &&
                harness.progressOf(named) == 3000L && harness.progressOf(copy) == 7000L
        }

    override suspend fun opensTheCopyOnDisk(scope: TestScope): Boolean =
        NovelReaderViewModelHarness.create(scope.testScheduler).use { harness ->
            val leading = harness.novel(harness.source("alpha"))
            val other = harness.novel(harness.source("beta"))
            val opened = harness.chapter(leading, 6.0)
            harness.download(harness.chapter(other, 6.0), "<p>The other source's copy on disk</p>")
            harness.merge(leading, other)
            val model = harness.open(leading, opened.id)
            scope.advanceUntilIdle()

            model.chapter.value?.html.orEmpty().contains("The other source's copy on disk")
        }

    override suspend fun nextIsTheCopyOnDisk(scope: TestScope, downloadedOnly: Boolean): Boolean =
        NovelReaderViewModelHarness.create(scope.testScheduler).use { harness ->
            val leading = harness.novel(harness.source("alpha"))
            val other = harness.novel(harness.source("beta"))
            val opened = harness.chapter(leading, 6.0)
            harness.chapter(leading, 7.0)
            harness.chapter(other, 6.0)
            val onDisk = harness.chapter(other, 7.0).also { harness.download(it, "<p>Seven on disk</p>") }
            harness.merge(leading, other)
            harness.downloadedOnly.set(downloadedOnly)
            val model = harness.open(leading, opened.id)
            scope.advanceUntilIdle()

            model.chapterNeighbours.value.next == onDisk.id
        }

    override suspend fun hiddenNextIsSteppedOver(scope: TestScope, at: Instant?, sourceScoped: Boolean): Boolean =
        NovelReaderViewModelHarness.create(scope.testScheduler).use { harness ->
            val leading = harness.novel(harness.source("alpha"))
            val other = harness.novel(harness.source("beta"))
            val opened = harness.chapter(leading, 6.0)
            val hidden = harness.chapter(leading, 7.0)
            val after = harness.chapter(leading, 8.0)
            harness.download(harness.chapter(other, 7.0), "<p>Seven on disk</p>")
            harness.merge(leading, other)
            harness.novelPreferences.hiddenChapters().set(emptySet<String>().hiding(setOf("alpha|${hidden.url}"), at))
            val model = harness.open(leading, opened.id, sourceScoped = sourceScoped)
            scope.advanceUntilIdle()

            model.chapterNeighbours.value.next == after.id
        }

    override suspend fun sheetShowsDownloaded(scope: TestScope, sourceScoped: Boolean): Boolean =
        NovelReaderViewModelHarness.create(scope.testScheduler).use { harness ->
            val leading = harness.novel(harness.source("alpha"))
            val other = harness.novel(harness.source("beta"))
            val opened = harness.chapter(leading, 6.0)
            harness.download(harness.chapter(other, 6.0), "<p>The other source's copy on disk</p>")
            harness.merge(leading, other)
            val model = harness.open(leading, opened.id, sourceScoped = sourceScoped)
            scope.advanceUntilIdle()

            // In group scope the opened row is swapped for the copy on disk; the sheet shows chapter 6 once.
            model.chapterRows(EnglishChapterTitleWords).first().single().downloadState == Download.State.DOWNLOADED
        }

    override suspend fun excludedSibling(scope: TestScope): ExcludedSiblingResult =
        NovelReaderViewModelHarness.create(scope.testScheduler).use { harness ->
            val leading = harness.novel(harness.source("alpha"))
            val other = harness.novel(harness.source("beta"))
            val opened = harness.chapter(leading, 6.0)
            val excluded = harness.chapter(other, 6.0, bookmark = true, scanlator = "Team")
            harness.download(excluded, "<p>Other copy</p>")
            harness.merge(leading, other)
            val details = harness.openDetails(leading)
            scope.advanceUntilIdle()
            details.setExcludedScanlators(setOf("Team"))
            scope.advanceUntilIdle()
            val deleted = mutableSetOf<Long>()
            every { harness.downloadManager.deleteChapters(any()) } answers {
                deleted += firstArg<List<reikai.domain.novel.model.NovelChapter>>().map { it.id }
            }
            val model = harness.open(leading, opened.id)
            scope.advanceUntilIdle()
            val row = model.chapterRows(EnglishChapterTitleWords).first().single()
            model.downloadChapter(listOf(opened.id), ChapterDownloadAction.DELETE)
            scope.advanceUntilIdle()
            ExcludedSiblingResult(row, model.bookmarked.value, deleted)
        }

    override suspend fun sheetDeleted(scope: TestScope, sourceScoped: Boolean): Pair<Boolean, Boolean> =
        NovelReaderViewModelHarness.create(scope.testScheduler).use { harness ->
            val leading = harness.novel(harness.source("alpha"))
            val other = harness.novel(harness.source("beta"))
            val opened = harness.chapter(leading, 6.0)
            val sibling = harness.chapter(other, 6.0)
            harness.merge(leading, other)
            val deleted = mutableSetOf<Long>()
            every { harness.downloadManager.deleteChapters(any()) } answers {
                deleted += firstArg<List<reikai.domain.novel.model.NovelChapter>>().map { it.id }
            }
            val model = harness.open(leading, opened.id, sourceScoped = sourceScoped)
            scope.advanceUntilIdle()

            model.downloadChapter(listOf(opened.id), ChapterDownloadAction.DELETE)
            scope.advanceUntilIdle()
            (opened.id in deleted) to (sibling.id in deleted)
        }
}
