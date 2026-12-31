package reikai.presentation.details

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import eu.kanade.domain.manga.model.downloadedFilter
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.ui.manga.MangaViewModel
import eu.kanade.tachiyomi.ui.manga.detailsDownloadManager
import eu.kanade.tachiyomi.ui.manga.mangaDetailsModel
import eu.kanade.tachiyomi.ui.manga.seedManga
import exh.debug.DebugToggles
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import mihon.domain.chapter.interactor.FilterChaptersForDownload
import mihon.domain.source.interactor.UpdateMangaFromRemote
import mihon.domain.source.models.RemoteMangaUpdate
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import reikai.domain.download.SourceContacts
import reikai.domain.library.ContentType
import reikai.domain.merge.NewChapterDownloads
import reikai.domain.merge.testNewChapterDownloads
import reikai.domain.novel.model.Novel
import reikai.domain.novel.model.NovelChapter
import reikai.domain.source.SourceKey
import reikai.novel.host.ChapterItem
import reikai.novel.host.SourceNovel
import reikai.presentation.novel.details.NovelDetailsState
import reikai.presentation.reader.NovelReaderViewModelHarness
import reikai.util.resetVirtualDispatchers
import reikai.util.virtualDispatchers
import tachiyomi.core.common.preference.TriState
import tachiyomi.data.Database
import tachiyomi.data.DatabaseBindings
import tachiyomi.data.chapter.ChapterRepositoryImpl
import tachiyomi.data.manga.MangaRepositoryImpl
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.source.service.SourceManager
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Which entry a merged series' pull-to-refresh judges each new chapter against for Download new chapters,
 * through each type's real details model: every member's new chapters against that member, so its own
 * library state, categories and read numbers decide, never the anchor's for all of them.
 */
class MergedNewChapterDownloadConformanceTest {

    @BeforeEach
    fun setUp() {
        virtualDispatchers(UnconfinedTestDispatcher())
        // Both read through Injekt in production; held at their shipped defaults.
        mockkStatic(DOWNLOADED_FILTER_FILE)
        every { any<Manga>().downloadedFilter(any()) } returns TriState.DISABLED
        mockkObject(DebugToggles.ENABLE_EXH_ROOT_REDIRECT)
        every { DebugToggles.ENABLE_EXH_ROOT_REDIRECT.enabled } returns DebugToggles.ENABLE_EXH_ROOT_REDIRECT.default
    }

    @AfterEach
    fun tearDown() {
        unmockkAll()
        resetVirtualDispatchers()
    }

    @ParameterizedTest
    @EnumSource(ContentType::class, names = ["MANGA", "NOVELS"])
    fun `each member's new chapters are judged against that member`(type: ContentType) = runTest {
        val judged = when (type) {
            ContentType.MANGA -> mangaJudged()
            else -> novelJudged()
        }

        judged shouldBe mapOf(Member.ANCHOR to setOf(Member.ANCHOR), Member.SIBLING to setOf(Member.SIBLING))
    }

    @ParameterizedTest
    @EnumSource(ContentType::class, names = ["MANGA", "NOVELS"])
    fun `a refresh counts as reaching each member's source`(type: ContentType) = runTest {
        val contacts = SourceContacts { 0L }
        val sources = when (type) {
            ContentType.MANGA -> mangaJudged(contacts).let { listOf(SourceKey.Manga(1L), SourceKey.Manga(2L)) }
            else -> novelJudged(contacts).let { listOf(SourceKey.Novel("alpha"), SourceKey.Novel("beta")) }
        }

        sources.map { contacts.waitBefore(it, floorMs = 1_000L) } shouldBe listOf(1_000L, 1_000L)
    }

    @ParameterizedTest
    @EnumSource(ContentType::class, names = ["MANGA", "NOVELS"])
    fun `a refresh queues only the new chapters no other source holds`(type: ContentType) = runTest {
        val asked = CopyOnWriteArrayList<Int>()
        val downloads = mockk<NewChapterDownloads> {
            coEvery { among<Any>(any(), any(), any(), any()) } answers {
                asked += secondArg<List<Any>>().size
                secondArg<List<Any>>().take(1)
            }
        }
        val queued = CopyOnWriteArrayList<Any>()

        when (type) {
            ContentType.MANGA -> mangaJudged(downloads = downloads, queued = queued)
            else -> novelJudged(downloads = downloads, queued = queued)
        }

        (asked.sum() to queued.size) shouldBe (2 to asked.size)
    }

    /** What the finished source stored is never new again, so no later refresh would queue it. */
    @ParameterizedTest
    @EnumSource(ContentType::class, names = ["MANGA", "NOVELS"])
    fun `leaving while one source still loads queues what the others found`(type: ContentType) = runTest {
        val queued = CopyOnWriteArrayList<Any>()

        when (type) {
            ContentType.MANGA -> mangaJudged(queued = queued, leaveWhileSiblingLoads = true)
            else -> novelJudged(queued = queued, leaveWhileSiblingLoads = true)
        }

        queued.size shouldBe 1
    }

    private enum class Member { ANCHOR, SIBLING }

    private fun TestScope.leave(model: ViewModel) {
        advanceUntilIdle()
        model.viewModelScope.cancel()
    }

    /** Entry the filter was asked about, to the entries owning the chapters it was handed, once all has run. */
    private fun TestScope.judgedOnce(calls: Map<Long, Set<Long>>, roleOf: (Long) -> Member): Map<Member, Set<Member>> {
        advanceUntilIdle()
        return calls.entries.associate { (owner, chapters) -> roleOf(owner) to chapters.mapTo(HashSet(), roleOf) }
    }

    private suspend fun TestScope.mangaJudged(
        contacts: SourceContacts = SourceContacts { 0L },
        downloads: NewChapterDownloads = testNewChapterDownloads(),
        queued: MutableList<Any> = mutableListOf(),
        leaveWhileSiblingLoads: Boolean = false,
    ): Map<Member, Set<Member>> {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        Database.Schema.create(driver).await()
        val database = DatabaseBindings.providesDatabase(driver)
        driver.seedManga(ANCHOR, chapterId = 101L, sourceId = 1L)
        driver.seedManga(SIBLING, chapterId = 201L, sourceId = 2L)
        val sources = listOf(1L, 2L).associateWith { id ->
            mockk<Source>(relaxed = true) {
                every { this@mockk.id } returns
                    id
            }
        }
        val sourceManager = mockk<SourceManager>(relaxed = true)
        coEvery { sourceManager.get(any()) } answers { sources[firstArg()] }
        coEvery { sourceManager.getOrStub(any()) } answers { sources[firstArg()] ?: mockk(relaxed = true) }
        val calls = ConcurrentHashMap<Long, Set<Long>>()
        val update = mockk<UpdateMangaFromRemote> {
            coEvery { this@mockk.invoke(any<Source>(), any(), any(), any(), any(), any(), any()) } coAnswers {
                val manga = secondArg<Manga>()
                if (leaveWhileSiblingLoads && manga.id == SIBLING) awaitCancellation()
                Result.success(
                    RemoteMangaUpdate(manga, listOf(Chapter.create().copy(id = 900L + manga.id, mangaId = manga.id))),
                )
            }
        }
        val filter = mockk<FilterChaptersForDownload> {
            coEvery { await(any(), any()) } answers {
                calls[firstArg<Manga>().id] = secondArg<List<Chapter>>().mapTo(HashSet()) { it.mangaId }
                secondArg()
            }
        }
        val store = ViewModelStore()
        val model = mangaDetailsModel(
            ANCHOR,
            MangaRepositoryImpl(database),
            ChapterRepositoryImpl(database),
            longArrayOf(ANCHOR, SIBLING),
            sourceManager = sourceManager,
            filterChaptersForDownload = filter,
            updateMangaFromRemote = update,
            sourceContacts = contacts,
            newChapterDownloads = downloads,
            downloadManager = detailsDownloadManager().also {
                coEvery { it.downloadChapters(any(), any(), any()) } answers {
                    val _ = queued.addAll(secondArg<List<Chapter>>())
                }
            },
        ).also { store.put("manga", it) }
        try {
            withTimeout(30_000) {
                model.state.filterIsInstance<MangaViewModel.State.Success>().first { it.mergeSources.size == 2 }
            }
            model.fetchAllFromSource(manualFetch = true)
            if (leaveWhileSiblingLoads) leave(model)
            return judgedOnce(calls) { if (it == ANCHOR) Member.ANCHOR else Member.SIBLING }
        } finally {
            // The model stops reading before the database closes.
            val job = model.viewModelScope.coroutineContext.job
            store.clear()
            job.join()
            driver.close()
        }
    }

    private suspend fun TestScope.novelJudged(
        contacts: SourceContacts = SourceContacts { 0L },
        downloads: NewChapterDownloads = testNewChapterDownloads(),
        queued: MutableList<Any> = mutableListOf(),
        leaveWhileSiblingLoads: Boolean = false,
    ): Map<Member, Set<Member>> =
        NovelReaderViewModelHarness.create(testScheduler).use { harness ->
            harness.sourceContacts = contacts
            harness.newChapterDownloads = downloads
            val alpha = harness.source("alpha")
            val beta = harness.source("beta")
            val anchor = harness.novel(alpha)
            val sibling = harness.novel(beta)
            harness.chapter(anchor, 1.0)
            harness.chapter(sibling, 1.0)
            harness.merge(anchor, sibling)
            alpha.details = { listingOf("alpha", anchor) }
            beta.details = { if (leaveWhileSiblingLoads) awaitCancellation() else listingOf("beta", sibling) }
            val calls = ConcurrentHashMap<Long, Set<Long>>()
            harness.filterChaptersForDownload = mockk {
                coEvery { await(any(), any()) } answers {
                    calls[firstArg<Novel>().id] = secondArg<List<NovelChapter>>().mapTo(HashSet()) { it.novelId }
                    secondArg()
                }
            }
            val model = harness.openDetails(anchor)
            withTimeout(10_000) {
                model.state.filterIsInstance<NovelDetailsState.Loaded>()
                    .first { it.mergeSources.size == 2 && it.sourceName == "alpha" }
            }
            model.refresh()
            if (leaveWhileSiblingLoads) leave(model)
            judgedOnce(calls) { if (it == anchor) Member.ANCHOR else Member.SIBLING }.also {
                val _ = queued.addAll(harness.queued)
            }
        }

    /** [novelId]'s stored first chapter plus one new one, as [sourceId] lists it. */
    private fun listingOf(sourceId: String, novelId: Long) = SourceNovel(
        path = "/novel/$sourceId/Novel",
        name = "Novel",
        chapters = listOf(
            ChapterItem(name = "Chapter 1.0", path = "/chapter/$novelId/1.0"),
            ChapterItem(name = "Chapter 2", path = "/new/$novelId"),
        ),
    )

    private companion object {
        const val DOWNLOADED_FILTER_FILE = "eu.kanade.domain.manga.model.MangaKt"
        const val ANCHOR = 1L
        const val SIBLING = 2L
    }
}
