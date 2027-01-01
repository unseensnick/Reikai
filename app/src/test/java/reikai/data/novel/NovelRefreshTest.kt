package reikai.data.novel

import android.content.Context
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import eu.kanade.tachiyomi.data.backup.create.creators.toBackupNovelChapter
import eu.kanade.tachiyomi.data.cache.CoverCache
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZoneContext
import kotlinx.datetime.daysUntil
import kotlinx.datetime.toLocalDateTime
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import reikai.data.chapter.ChapterNumberOverrideRepositoryImpl
import reikai.data.chapter.ReleaseLedger
import reikai.data.chapter.ReleaseTransfers
import reikai.domain.chapter.ChapterNumberOverrideRepository
import reikai.domain.chapter.ChapterRecovery
import reikai.domain.chapter.ChapterRefreshDeferred
import reikai.domain.chapter.InMemoryChapterCopyMarks
import reikai.domain.chapter.NoChapterNumberOverrides
import reikai.domain.chapter.NoChapterTombstones
import reikai.domain.chapter.RecoveryDownloads
import reikai.domain.chapter.ReleaseFiles
import reikai.domain.chapter.noHiddenCarry
import reikai.domain.entry.EntryId
import reikai.domain.entry.signedKey
import reikai.domain.library.StoredType
import reikai.domain.novel.NovelRepository
import reikai.domain.novel.model.Novel
import reikai.domain.novel.model.NovelChapter
import reikai.domain.novel.model.NovelHistory
import reikai.domain.novel.model.NovelUpdate
import reikai.novel.download.NovelDownloadManager
import reikai.novel.host.ChapterItem
import reikai.novel.host.LnPluginHost
import reikai.novel.host.NovelItem
import reikai.novel.host.SourceNovel
import reikai.novel.host.SourcePage
import reikai.novel.source.LockedSeriesSource
import reikai.novel.source.NovelSource
import reikai.util.idleAppScope
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.core.common.preference.InMemoryPreferenceStore.InMemoryPreference
import tachiyomi.data.Database
import tachiyomi.data.DatabaseBindings
import tachiyomi.domain.chapter.model.NoChaptersException
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.manga.model.MangaCover
import java.io.File
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Instant

/** A library refresh over the real SQL, with the plugin host faked by [PagedSource]. */
class NovelRefreshTest {

    private lateinit var driver: JdbcSqliteDriver
    private lateinit var database: Database
    private lateinit var novels: RecordingNovelRepository
    private lateinit var chapters: NovelChapterRepositoryImpl
    private lateinit var coverCache: CoverCache

    @TempDir
    lateinit var cacheRoot: File

    private val libraryPreferences = LibraryPreferences(
        InMemoryPreferenceStore(
            sequenceOf(
                InMemoryPreference(
                    "mark_duplicate_read_chapter_read",
                    setOf(LibraryPreferences.MARK_DUPLICATE_CHAPTER_READ_NEW),
                    emptySet(),
                ),
            ),
        ),
    )

    @BeforeEach
    fun setUp() {
        runTest {
            driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
            Database.Schema.create(driver).await()
            database = DatabaseBindings.providesDatabase(driver)
            novels = RecordingNovelRepository(NovelRepositoryImpl(database))
            chapters = NovelChapterRepositoryImpl(database)
            val context = mockk<Context> {
                every { getExternalFilesDir(any()) } answers { File(cacheRoot, firstArg<String>()).apply { mkdirs() } }
            }
            coverCache = CoverCache(idleAppScope(), context)
        }
    }

    @AfterEach
    fun tearDown() {
        driver.close()
    }

    private suspend fun storedNovel(
        nextUpdate: LocalDate? = null,
        totalPages: Long = 1L,
        cover: String? = null,
    ): Novel {
        val id = novels.insert(
            Novel.create().copy(
                source = "src",
                url = "/novel",
                title = "Novel",
                favoriteAt = Instant.fromEpochMilliseconds(0L),
                nextUpdate = nextUpdate,
                totalPages = totalPages,
                thumbnailUrl = cover,
            ),
        )!!
        return novels.getById(id)!!
    }

    private suspend fun storedChapter(novel: Novel, url: String, number: Double, read: Boolean, page: String = "") {
        val _ = chapters.insert(
            NovelChapter(
                id = -1L, novelId = novel.id, url = url, name = "Chapter $number", read = read, bookmark = false,
                lastTextProgress = 0L, chapterNumber = number, sourceOrder = 0L,
                dateFetch = Instant.fromEpochMilliseconds(0L), dateUpload = null,
                page = page,
            ),
        )
    }

    private suspend fun refresh(
        novel: Novel,
        source: NovelSource,
        manualFetch: Boolean = false,
        preferences: LibraryPreferences = libraryPreferences,
        downloadManager: NovelDownloadManager = mockk(relaxed = true),
        viewedPage: Long? = null,
        updateDetails: Boolean = true,
        recovery: (() -> ChapterRecovery)? = null,
    ) = refreshNovelFromSource(
        novel,
        source,
        chapters,
        novels,
        preferences,
        NovelChapterSyncRules(
            NoChapterNumberOverrides,
            InMemoryChapterCopyMarks(),
            NoChapterTombstones,
            noHiddenCarry(),
            recovery,
        ),
        coverCache,
        novelDownloadManager = downloadManager,
        manualFetch = manualFetch,
        fetchWindow = LocalDate(1970, 1, 1)..LocalDate(1970, 1, 3),
        viewedPage = viewedPage,
        updateDetails = updateDetails,
    )

    /**
     * The service that sets a missing chapter aside, over this database with nothing downloaded. Without it every
     * refresh that misses a chapter is put off, so a test that one is put off for another reason passes either way.
     */
    private fun recovery(): ChapterRecovery {
        val ledger = ReleaseLedger(database)
        val noFiles = mockk<ReleaseFiles> { coEvery { locate(any(), any(), any()) } returns null }
        val downloads = mockk<RecoveryDownloads>(relaxed = true) {
            coEvery { withOwnerFiles<Any?>(any(), any(), any()) } coAnswers { thirdArg<suspend () -> Any?>().invoke() }
            every { ready(any(), any()) } returns true
            coEvery { scan(any(), any()) } returns noFiles
        }
        return ChapterRecovery(ledger, ReleaseTransfers(ledger), downloads, noHiddenCarry(), mockk(relaxed = true))
    }

    /** A refresh writes only what the source owns, so a change made to the novel since the job read it stays. */
    @Test
    fun `a library change made while a refresh runs survives it`() = runTest {
        val novel = storedNovel()
        val _ = novels.update(
            NovelUpdate(novel.id) {
                favoriteAt = null
                notes = "x"
            },
        )

        val _ = refresh(novel, PagedSource(oneChapter, summary = "New description"))

        novels.getById(novel.id)!!.let { it.favorite to it.notes } shouldBe (false to "x")
    }

    /** A local series' parse and row sync run inside one hold of its own folder's lock, so no move lands between. */
    @Test
    fun `a refresh parses and writes its chapters inside the lock on its own folder`() = runTest {
        val novel = storedNovel()
        val source = LockedSource(PagedSource(oneChapter)) { chapters.getByNovelId(novel.id).size }

        val _ = refresh(novel, source)

        Triple(source.parsedInside, source.rowsAtRelease, source.lockedPaths) shouldBe Triple(true, 1, listOf("/novel"))
    }

    /** A relink moves the stored address while the screen still holds the novel it showed before. */
    @Test
    fun `a refresh handed the novel from before a relink parses its new address`() = runTest {
        val novel = storedNovel()
        val source = LockedSource(PagedSource(oneChapter)) { chapters.getByNovelId(novel.id).size }

        val _ = refresh(novel.copy(url = "/old"), source)

        source.parsedPaths shouldBe listOf("/novel")
    }

    @Test
    fun `a chapters-only refresh walks new pages without changing the cover or genres`() = runTest {
        val novel = storedNovel(cover = COVER)
        val source = PagedSource(
            oneChapter,
            mapOf("2" to listOf(chapter("/c/2", 2.0))),
            genres = "Fantasy",
            cover = "https://example.org/another.jpg",
        )

        val result = refresh(novel, source, updateDetails = false)

        result.newChapters.map { it.url } shouldBe listOf("/c/1", "/c/2")
        val stored = novels.getById(novel.id)!!
        stored.totalPages shouldBe 2L
        stored.thumbnailUrl shouldBe COVER
        stored.genre shouldBe novel.genre
    }

    @Test
    fun `a refresh stores the source's new genres`() = runTest {
        val novel = storedNovel()

        val _ = refresh(novel, PagedSource(oneChapter, genres = "Fantasy, Drama"))

        novels.getById(novel.id)!!.genre shouldBe listOf("Fantasy", "Drama")
    }

    @Test
    fun `a library novel keeps its title while titles are not updated to match the source`() = runTest {
        val novel = storedNovel()

        val _ = refresh(novel, PagedSource(oneChapter, title = "Renamed"))

        novels.getById(novel.id)!!.title shouldBe "Novel"
    }

    @Test
    fun `a library novel's downloads follow a title updated to match the source`() = runTest {
        val novel = storedNovel()
        val downloads = mockk<NovelDownloadManager>(relaxed = true)

        val _ = refresh(
            novel,
            PagedSource(oneChapter, title = "Renamed"),
            preferences = updatingTitles,
            downloadManager = downloads,
        )

        coVerify { val _ = downloads.renameNovel(match { it.title == "Novel" }, "Renamed", any()) }
    }

    @Test
    fun `a chapter rename uses the retained folder when a title rename is refused`() = runTest {
        val novel = storedNovel()
        storedChapter(novel, "/c/1", 1.0, false)
        val downloads = mockk<NovelDownloadManager>(relaxed = true) {
            coEvery { renameNovel(any(), "Renamed", any()) } returns null
        }
        val source = PagedSource(listOf(oneChapter.single().copy(name = "Chapter 1.0 New")), title = "Renamed")
        val _ = refresh(novel, source, preferences = updatingTitles, downloadManager = downloads)
        coVerify { downloads.renameChapter(match { it.title == novel.title }, any(), any()) }
    }

    @Test
    fun `a protected folder keeps its old novel title and stores refreshed details`() = runTest {
        val novel = storedNovel()
        val downloads = mockk<NovelDownloadManager> {
            coEvery { renameNovel(novel, "Renamed", any()) } returns null
        }
        val refreshed = storeRefreshedNovel(
            novel,
            novel.copy(title = "Renamed", author = "Updated"),
            novels,
            updatingTitles,
            downloads,
            mockk(relaxed = true),
        )

        refreshed.title shouldBe novel.title
        val stored = novels.getById(novel.id)!!
        stored.title shouldBe novel.title
        stored.author shouldBe "Updated"
    }

    // A plugin fills a name its page lacks with a placeholder (webnovel.ts `'No Title Found'`).
    @Test
    fun `a refresh whose source sends only a placeholder name keeps the novel's title`() = runTest {
        val novel = storedNovel()

        val _ = refresh(novel, PagedSource(oneChapter, title = "No Title Found"), preferences = updatingTitles)

        novels.getById(novel.id)!!.title shouldBe "Novel"
    }

    /** Manga's sync raises the same exception, which both details screens and both update jobs word as "No chapters found". */
    @Test
    fun `a refresh that finds no chapters fails with NoChaptersException`() = runTest {
        shouldThrow<NoChaptersException> { refresh(storedNovel(), PagedSource(emptyList())) }
    }

    @Test
    fun `a refresh that finds no chapters still stores the source's details`() = runTest {
        val novel = storedNovel()

        val _ = runCatching { refresh(novel, PagedSource(emptyList(), summary = "New description")) }

        novels.getById(novel.id)!!.description shouldBe "New description"
    }

    /** A cover the details refresh reloads, as manga's does; the rule itself is pinned by `RefreshedCoverTest`. */
    @Test
    fun `a refresh asked for by hand reloads a cover whose address did not change`() = runTest {
        val novel = storedNovel(cover = COVER)
        val cached = coverCache.getCoverFile(COVER)!!.apply { writeText("stale") }

        val _ = refresh(novel, PagedSource(oneChapter, cover = COVER), manualFetch = true)

        (cached.exists() to (novels.getById(novel.id)!!.coverLastModified != null)) shouldBe (false to true)
    }

    @Test
    fun `a background refresh leaves a cover whose address did not change`() = runTest {
        val novel = storedNovel(cover = COVER)
        val cached = coverCache.getCoverFile(COVER)!!.apply { writeText("kept") }

        val _ = refresh(novel, PagedSource(oneChapter, cover = COVER))

        (cached.exists() to novels.getById(novel.id)!!.coverLastModified) shouldBe (true to null)
    }

    private val oneChapter get() = listOf(chapter("/c/1", 1.0))

    private val updatingTitles = LibraryPreferences(
        InMemoryPreferenceStore(sequenceOf(InMemoryPreference("pref_update_library_manga_titles", true, false))),
    )

    @Test
    fun `a new copy of a read chapter is not reported as new`() = runTest {
        val novel = storedNovel()
        storedChapter(novel, "/c/12-a", 12.0, read = true)
        val source = PagedSource(listOf(chapter("/c/12-a", 12.0), chapter("/c/12-b", 12.0)))

        refresh(novel, source).newChapters shouldBe emptyList()
    }

    @Test
    fun `an unverified rewrite leaves the previous listing intact`() = runTest {
        val novel = storedNovel()
        // Unread, so the duplicate-read rule cannot be what holds it back.
        storedChapter(novel, "/c/12-a", 12.0, read = false)
        // A later row, so the re-listed one cannot take the removed row's id back.
        storedChapter(novel, "/c/13", 13.0, read = false)
        val source = PagedSource(listOf(chapter("/c/13", 13.0), chapter("/c/12-b", 12.0)))

        shouldThrow<ChapterRefreshDeferred> { refresh(novel, source) }
        storedUrls(novel) shouldBe listOf("/c/12-a", "/c/13")
    }

    @Test
    fun `a new copy of a chapter read on another page is not reported as new`() = runTest {
        val novel = storedNovel()
        storedChapter(novel, "/c/12-a", 12.0, read = true, page = "1")
        val source = PagedSource(listOf(chapter("/c/12-a", 12.0)), mapOf("2" to listOf(chapter("/c/12-b", 12.0))))

        refresh(novel, source).newChapters shouldBe emptyList()
    }

    @Test
    fun `a partial walk with no surviving link checks the skipped pages once before deferring`() = runTest {
        val novel = storedPages(mark = 4L, last = 4)
        val source = PagedSource(
            listOf(chapter("/new1", 1.0)),
            (2..4).associate { "$it" to listOf(chapter("/new$it", it.toDouble())) },
        )
        // This harness has no recovery service. Even a complete walk must preserve the old list.
        shouldThrow<ChapterRefreshDeferred> { refresh(novel, source) }
        source.fetchedPages.sorted() shouldBe listOf("2", "3", "4")
        storedUrls(novel) shouldBe listOf("/c/1", "/c/2", "/c/3", "/c/4")
    }

    @Test
    fun `unknown page count holds only the renumbered chapter and still receives new arrivals`() = runTest {
        val novel = storedPages(mark = 4L, last = 4)
        val prior = rowsFor(novel, "/c/4").single()
        val source = PagedSource(
            listOf(chapter("/c/1", 1.0)),
            mapOf("4" to listOf(chapter("/c/4", 6.0), chapter("/new", 7.0))),
            totalPages = 0,
        )
        refresh(novel, source).newChapters.map { it.url } shouldBe listOf("/new")
        rowsFor(novel, "/c/4").single() shouldBe prior
        source.fetchedPages shouldBe listOf("4")
    }

    @Test
    fun `an unknown page count checks skipped pages without inferring absence`() = runTest {
        val novel = storedPages(mark = 4L, last = 4)
        val source = PagedSource(
            listOf(chapter("/new1", 1.0)),
            (2..4).associate { "$it" to listOf(chapter("/new$it", it.toDouble())) },
            totalPages = 0,
        )
        shouldThrow<ChapterRefreshDeferred> { refresh(novel, source) }
        source.fetchedPages.sorted() shouldBe listOf("2", "3", "4")
        storedUrls(novel) shouldBe listOf("/c/1", "/c/2", "/c/3", "/c/4")

        // The missing URL can be on an unvisited middle page after an insertion.
        val shifted = PagedSource(
            listOf(chapter("/new1", 1.0)),
            mapOf(
                "2" to listOf(chapter("/c/1", 1.0), chapter("/c/2", 2.0)),
                "3" to listOf(chapter("/c/3", 3.0)),
                "4" to listOf(chapter("/c/4", 4.0)),
            ),
            totalPages = 0,
        )
        val _ = refresh(novel, shifted)
        storedUrls(novel) shouldBe listOf("/c/1", "/c/2", "/c/3", "/c/4", "/new1")
    }

    @Test
    fun `one surviving link cannot conceal a rewrite on the other visited page`() = runTest {
        val novel = storedPages(mark = 4L, last = 4)
        val source = PagedSource(
            listOf(chapter("/c/1", 1.0)),
            (2..4).associate { "$it" to listOf(chapter("/new$it", it.toDouble())) },
        )
        shouldThrow<ChapterRefreshDeferred> { refresh(novel, source) }
        source.fetchedPages.sorted() shouldBe listOf("2", "3", "4")
        storedUrls(novel) shouldBe listOf("/c/1", "/c/2", "/c/3", "/c/4")
    }

    @Test
    fun `a complete paged link rewrite keeps the previous listing`() = runTest {
        val novel = storedPages(mark = 2L, last = 2)
        val before = chapters.getByNovelId(novel.id)
        val source = PagedSource(listOf(chapter("/new1", 1.0)), mapOf("2" to listOf(chapter("/new2", 2.0))))

        shouldThrow<ChapterRefreshDeferred> { refresh(novel, source) }

        chapters.getByNovelId(novel.id) shouldBe before
    }

    @Test
    fun `a conflict on the last page preserves the whole list and the old title`() = runTest {
        val novel = threeStoredPages()
        val before = chapters.getByNovelId(novel.id)
        val source = PagedSource(
            oneChapter + chapter("/new", 4.0),
            mapOf("2" to listOf(chapter("/c/2", 2.0)), "3" to listOf(chapter("/c/3", 77.0))),
            title = "Renamed",
        )

        shouldThrow<ChapterRefreshDeferred> { refresh(novel, source, preferences = updatingTitles) }

        chapters.getByNovelId(novel.id) shouldBe before
        novels.getById(novel.id)!!.title shouldBe novel.title
    }

    @Test
    fun `a missing plugin number preserves the last value until the list is renumbered`() = runTest {
        val novel = storedNovel()
        val item = chapter("/a", 1.0).copy(name = "Opening")
        val _ = refresh(novel, PagedSource(listOf(item)))
        val old = rowsFor(novel, "/a").single().copy(read = true, bookmark = true)
        chapters.update(old) shouldBe true

        val _ = refresh(novel, PagedSource(listOf(item.copy(chapterNumber = null))))
        rowsFor(novel, "/a").single() shouldBe old
        val _ = refresh(novel, PagedSource(listOf(item.copy(chapterNumber = 2.0))))
        val shifted = rowsFor(novel, "/a").single()
        shifted.id shouldBe old.id
        shifted.rawChapterNumber shouldBe 2.0
        shifted.read shouldBe true
        shifted.bookmark shouldBe true
    }

    @Test
    fun `a rounded backup accepts a precise plugin number and later corrections at the same link`() = runTest {
        val novel = storedNovel()
        val item = chapter("/a", 1.0001).copy(name = "Opening")
        val _ = refresh(novel, PagedSource(listOf(item)))
        val original = rowsFor(novel, "/a").single().copy(read = true)
        val restored = original.toBackupNovelChapter().toChapterImpl(novel.id)
        restored.rawChapterNumber shouldBe null
        chapters.update(restored.copy(id = original.id)) shouldBe true

        refresh(novel, PagedSource(listOf(item))).newChapters shouldBe emptyList()
        rowsFor(novel, "/a").single() shouldBe original
        refresh(novel, PagedSource(listOf(item.copy(chapterNumber = 1.0002)))).newChapters shouldBe emptyList()
        val corrected = rowsFor(novel, "/a").single()
        corrected.id shouldBe original.id
        corrected.rawChapterNumber shouldBe 1.0002
        corrected.read shouldBe true
    }

    @Test
    fun `an unvisited middle volume prevents marking a bare new chapter read`() = runTest {
        val novel = storedNovel(totalPages = 3L)
        storedChapter(novel, "/a", 1.0, read = true, page = "1")
        storedChapter(novel, "/b", 1.0, read = false, page = "2")
        storedChapter(novel, "/c", 2.0, read = false, page = "3")
        val middle = rowsFor(novel, "/b").single()
        chapters.update(middle.copy(name = "Vol. 2 Ch. 1")) shouldBe true
        val source = PagedSource(
            listOf(chapter("/a", 1.0).copy(name = "Vol. 1 Ch. 1")),
            mapOf("3" to listOf(chapter("/c", 2.0), chapter("/new", 1.0))),
            totalPages = 3,
        )

        refresh(novel, source).newChapters.map { it.url } shouldBe listOf("/new")
        rowsFor(novel, "/new").single().read shouldBe false
    }

    @Test
    fun `an unseen page cannot mark a new link read`() = runTest {
        val novel = storedNovel(totalPages = 2L)
        storedChapter(novel, "/old", 12.0, read = true, page = "2")

        val _ = syncPage(novel, listOf(chapter("/new", 12.0)), "1")

        rowsFor(novel, "/new").single().read shouldBe false
        rowsFor(novel, "/old").single().read shouldBe true
    }

    @Test
    fun `new chapters on every walked page are reported`() = runTest {
        val source = PagedSource(
            listOf(chapter("/c/1", 1.0)),
            mapOf("2" to listOf(chapter("/c/2", 2.0)), "3" to listOf(chapter("/c/3", 3.0))),
        )

        refresh(storedNovel(), source).newChapters.map { it.url } shouldBe listOf("/c/1", "/c/2", "/c/3")
    }

    @Test
    fun `a refreshed paged novel's first page is stored as page one`() = runTest {
        val novel = storedNovel()

        val _ = refresh(novel, PagedSource(oneChapter, mapOf("2" to listOf(chapter("/c/2", 2.0)))))

        rowsFor(novel, "/c/1").map { it.page } shouldBe listOf("1")
    }

    @Test
    fun `a paged refresh predicts the next update once`() = runTest {
        val source = PagedSource(
            listOf(chapter("/c/1", 1.0)),
            mapOf("2" to listOf(chapter("/c/2", 2.0)), "3" to listOf(chapter("/c/3", 3.0))),
        )

        val _ = refresh(storedNovel(nextUpdate = LocalDate(1970, 1, 1)), source, manualFetch = true)

        novels.predictions shouldBe 1
    }

    /**
     * A weekly interval the user set, last updated three days ago: due in four days, unless the refresh
     * found a release, which the next check then counts a whole week from.
     */
    private suspend fun weeklyNovelUpdatedThreeDaysAgo(): Novel {
        val novel = storedNovel()
        val _ = novels.update(
            NovelUpdate(novel.id) {
                fetchInterval = -7
                lastUpdate = Clock.System.now() - 3.days
            },
        )
        return novels.getById(novel.id)!!
    }

    private suspend fun daysUntilNextUpdate(novel: Novel): Int {
        val zone = TimeZoneContext.System.currentTimeZone()
        val today = Clock.System.now().toLocalDateTime(zone).date
        return today.daysUntil(novels.getById(novel.id)!!.nextUpdate!!)
    }

    private val twoPages get() = PagedSource(listOf(chapter("/c/2", 2.0)), mapOf("2" to listOf(chapter("/c/1", 1.0))))

    // Page 2 syncs after the page 1 this refresh just stored, so the novel already has chapters by then.
    @Test
    fun `a paged novel's first fetch is not counted as a release`() = runTest {
        val novel = weeklyNovelUpdatedThreeDaysAgo()

        val _ = refresh(novel, twoPages)

        daysUntilNextUpdate(novel) shouldBe 4
    }

    // An opened novel stored only page 1, so page 2 fills in the back catalogue.
    @Test
    fun `chapters on a page the novel never stored are not counted as a release`() = runTest {
        val novel = weeklyNovelUpdatedThreeDaysAgo()
        storedChapter(novel, "/c/2", 2.0, read = false, page = "1")

        val _ = refresh(novel, twoPages)

        daysUntilNextUpdate(novel) shouldBe 4
    }

    @Test
    fun `a new chapter on a page the novel stored is counted as a release`() = runTest {
        val novel = weeklyNovelUpdatedThreeDaysAgo()
        storedChapter(novel, "/c/2", 2.0, read = false, page = "1")
        storedChapter(novel, "/c/1", 1.0, read = false, page = "2")
        val source = PagedSource(
            listOf(chapter("/c/3", 3.0), chapter("/c/2", 2.0)),
            mapOf("2" to listOf(chapter("/c/1", 1.0))),
        )

        val _ = refresh(novel, source)

        daysUntilNextUpdate(novel) shouldBe 7
    }

    /**
     * A newest-first paged source after one release: page 1 was 100..76 and page 2 75..51, and chapter 101
     * pushed 76 onto page 2. The third page keeps page 2 out of this refresh's walk, as it is for any middle
     * page, so 76 reaches page 2 only through a later page sync.
     */
    private suspend fun novelAfterARelease(): Pair<Novel, PagedSource> {
        val novel = storedNovel(totalPages = 3L)
        (100 downTo 76).forEach { storedChapter(novel, "/c/$it", it.toDouble(), read = it == 76, page = "1") }
        (75 downTo 51).forEach { storedChapter(novel, "/c/$it", it.toDouble(), read = false, page = "2") }
        val source = PagedSource(
            (101 downTo 77).map { chapter("/c/$it", it.toDouble()) },
            mapOf("2" to (76 downTo 52).map { chapter("/c/$it", it.toDouble()) }, "3" to emptyList()),
        )
        return novel to source
    }

    private suspend fun rowsFor(novel: Novel, url: String) = chapters.getByNovelId(novel.id).filter { it.url == url }

    private suspend fun syncPage(novel: Novel, source: PagedSource, page: String) =
        syncPage(novel, source.parsePage(novel.url, page).chapters!!, page)

    private suspend fun syncPage(
        novel: Novel,
        items: List<ChapterItem>,
        page: String,
        overrides: ChapterNumberOverrideRepository = NoChapterNumberOverrides,
    ) = syncChaptersWithNovelSource(
        items,
        novels.getById(novel.id)!!,
        chapters,
        novels,
        libraryPreferences,
        NovelChapterSyncRules(
            overrides,
            InMemoryChapterCopyMarks(),
            NoChapterTombstones,
            noHiddenCarry(),
        ),
        page = page,
        novelDownloadManager = mockk(relaxed = true),
    )

    /** Its source number is unknown until its own page is read again, which a sync of another page does not do. */
    @Test
    fun `a sync of another page keeps the number a correction replaced`() = runTest {
        val novel = storedNovel(totalPages = 2L)
        storedChapter(novel, "/c/1", 1.0, read = false, page = "1")
        storedChapter(novel, "/c/2", 30.0, read = false, page = "2")
        chapters.update(rowsFor(novel, "/c/2").single().copy(name = "Finale")) shouldBe true
        val overrides = ChapterNumberOverrideRepositoryImpl(database)
        overrides.set(StoredType.NOVELS, novel.id, "/c/2", 31.0)

        val _ = syncPage(novel, listOf(chapter("/c/1", 1.0), chapter("/c/new", 2.0)), "1", overrides)

        overrides.getByOwner(StoredType.NOVELS, novel.id).getValue("/c/2").sourceNumber shouldBe 30.0
        rowsFor(novel, "/c/2").single().chapterNumber shouldBe 31.0
    }

    @Test
    fun `a chapter pushed off the first page keeps its row and read state`() = runTest {
        val (novel, source) = novelAfterARelease()
        val before = rowsFor(novel, "/c/76").map { it.id to it.read }

        val _ = refresh(novel, source)

        rowsFor(novel, "/c/76").map { it.id to it.read } shouldBe before
    }

    @Test
    fun `a chapter pushed onto the next page is not reported as new there`() = runTest {
        val (novel, source) = novelAfterARelease()
        val _ = refresh(novel, source)

        syncPage(novel, source, "2").newChapters shouldBe emptyList()
    }

    @Test
    fun `a chapter pushed onto the next page moves there once and stays read`() = runTest {
        val (novel, source) = novelAfterARelease()
        val id = rowsFor(novel, "/c/76").single().id
        val _ = refresh(novel, source)

        val _ = syncPage(novel, source, "2")

        rowsFor(novel, "/c/76").map { Triple(it.id, it.read, it.page) } shouldBe listOf(Triple(id, true, "2"))
    }

    private suspend fun open(source: PagedSource, path: String = "/opened") =
        insertOpenedNovel(
            source.parseNovel(path),
            source.id,
            novels,
            chapters,
            libraryPreferences,
            NovelChapterSyncRules(
                NoChapterNumberOverrides,
                InMemoryChapterCopyMarks(),
                NoChapterTombstones,
                noHiddenCarry(),
            ),
            novelDownloadManager = mockk(relaxed = true),
        )!!

    /** A three-page novel stored through its last page, with one chapter per page. */
    private suspend fun threeStoredPages(): Novel {
        val novel = storedNovel(totalPages = 3L)
        (1..3).forEach { storedChapter(novel, "/c/$it", it.toDouble(), read = false, page = "$it") }
        return novel
    }

    private fun pagesThrough(last: Int, failingOnce: MutableSet<String> = mutableSetOf()) = PagedSource(
        listOf(chapter("/c/1", 1.0)),
        (2..last).associate { "$it" to listOf(chapter("/c/$it", it.toDouble())) },
        failingOnce = failingOnce,
    )

    @Test
    fun `a page that failed during a walk is fetched by the next refresh`() = runTest {
        val novel = threeStoredPages()
        val source = pagesThrough(6, failingOnce = mutableSetOf("5"))
        val _ = refresh(novel, source)

        refresh(novels.getById(novel.id)!!, source).newChapters.map { it.url } shouldBe listOf("/c/5")
    }

    @Test
    fun `a shrinking list that omits a chapter keeps all pages and the walk position`() = runTest {
        val novel = threeStoredPages()

        shouldThrow<ChapterRefreshDeferred> { refresh(novel, pagesThrough(2)) }

        novels.getById(novel.id)!!.totalPages shouldBe 3L
        storedUrls(novel) shouldBe listOf("/c/1", "/c/2", "/c/3")
    }

    @Test
    fun `a shrink that visits a skipped page stores its back catalogue without announcing it`() = runTest {
        val novel = storedNovel(totalPages = 4L)
        storedChapter(novel, "/c/1", 1.0, read = false, page = "1")
        storedChapter(novel, "/c/4", 4.0, read = true, page = "4")
        val source = PagedSource(
            oneChapter,
            mapOf("2" to listOf(chapter("/c/2", 2.0)), "3" to listOf(chapter("/c/4", 4.0))),
        )

        val result = refresh(novel, source)

        result.newChapters shouldBe emptyList()
        rowsFor(novel, "/c/2").single().page shouldBe "2"
        rowsFor(novel, "/c/4").single().read shouldBe true
    }

    /** Page 2 sits below the last page, which a walk would not fetch again, so the chapter moved there unseen. */
    @Test
    fun `a chapter moved down from a dropped page keeps its row and read state`() = runTest {
        val novel = storedNovel(totalPages = 4L)
        (1..4).forEach { storedChapter(novel, "/c/$it", it.toDouble(), read = it == 4, page = "$it") }
        val id = rowsFor(novel, "/c/4").single().id
        val source = PagedSource(
            listOf(chapter("/c/1", 1.0)),
            mapOf("2" to listOf(chapter("/c/2", 2.0), chapter("/c/4", 4.0)), "3" to listOf(chapter("/c/3", 3.0))),
        )

        val _ = refresh(novel, source)

        rowsFor(novel, "/c/4").map { Triple(it.id, it.read, it.page) } shouldBe listOf(Triple(id, true, "2"))
    }

    @ParameterizedTest
    @CsvSource("true, 1", "false, 3")
    fun `a shrinking novel with no first page in details keeps a moved chapter's state`(
        firstPageAvailable: Boolean,
        expectedPage: String,
    ) = runTest {
        val novel = storedPages(mark = 3L, last = 3)
        val moved = rowsFor(novel, "/c/3").single().copy(bookmark = true, lastTextProgress = 4_000L)
        chapters.update(moved) shouldBe true
        val history = NovelHistoryRepositoryImpl(database)
        val lastRead = Instant.fromEpochMilliseconds(1_000L)
        history.restoreHistory(moved.id, lastRead, duration = 800L)
        val source = PagedSource(
            firstPage = emptyList(),
            otherPages = mapOf(
                "1" to if (firstPageAvailable) oneChapter + chapter("/c/3", 3.0) else emptyList(),
                "2" to listOf(chapter("/c/2", 2.0)),
            ),
            totalPages = 2,
        )

        val result = runCatching { refresh(novel, source) }
        (result.exceptionOrNull() is ChapterRefreshDeferred) shouldBe !firstPageAvailable

        val saved = rowsFor(novel, "/c/3").single()
        saved.id shouldBe moved.id
        saved.page shouldBe expectedPage
        saved.read shouldBe true
        saved.bookmark shouldBe true
        saved.lastTextProgress shouldBe 4_000L
        history.getHistoryByNovelId(novel.id) shouldBe listOf(NovelHistory(moved.id, lastRead, 800L))
    }

    /** A failed page may be where a dropped page's chapters moved, so nothing past the last page goes this time. */
    @Test
    fun `a page that failed to load keeps the chapters of a dropped page`() = runTest {
        val novel = storedNovel(totalPages = 4L)
        (1..4).forEach { storedChapter(novel, "/c/$it", it.toDouble(), read = false, page = "$it") }

        shouldThrow<ChapterRefreshDeferred> { refresh(novel, pagesThrough(3, failingOnce = mutableSetOf("2"))) }

        rowsFor(novel, "/c/4").map { it.page } shouldBe listOf("4")
    }

    /** A novel stored through page [mark] with one chapter on each of pages 1 to [last], the one on [last] read. */
    private suspend fun storedPages(mark: Long, last: Int): Novel {
        val novel = storedNovel(totalPages = mark)
        (1..last).forEach { storedChapter(novel, "/c/$it", it.toDouble(), read = it == last, page = "$it") }
        return novel
    }

    /** A source listing one chapter on each of pages 1 to [last], whose parse reports [reported] pages. */
    private fun listing(last: Int, reported: Int) = PagedSource(
        listOf(chapter("/c/1", 1.0)),
        (2..last).associate { "$it" to listOf(chapter("/c/$it", it.toDouble())) },
        totalPages = reported,
    )

    private suspend fun storedUrls(novel: Novel) = chapters.getByNovelId(novel.id).map { it.url }.sorted()

    // Several plugins report 0 pages when their count parse misses, which says nothing about the novel's pages.
    @Test
    fun `a parse reporting no page count keeps the rows on later pages`() = runTest {
        val novel = storedPages(mark = 3L, last = 3)
        val before = rowsFor(novel, "/c/3").map { it.id to it.read }

        val _ = refresh(novel, listing(3, reported = 0))

        rowsFor(novel, "/c/3").map { it.id to it.read } shouldBe before
    }

    /** The stored count is how far walks got, not the source's count, so rows past it are no page the source dropped. */
    @Test
    fun `a parse reporting no page count drops no page past the stored count`() = runTest {
        val novel = storedPages(mark = 2L, last = 4)

        val _ = refresh(novel, listing(4, reported = 0))

        storedUrls(novel) shouldBe listOf("/c/1", "/c/2", "/c/3", "/c/4")
    }

    /** A challenge page loads without an error yet lists nothing, and it may be where a dropped page's chapters went. */
    @Test
    fun `an empty page in a dropping walk keeps the chapters of a dropped page`() = runTest {
        val novel = storedPages(mark = 4L, last = 4)
        val source = PagedSource(
            listOf(chapter("/c/1", 1.0)),
            mapOf("2" to emptyList(), "3" to listOf(chapter("/c/3", 3.0))),
        )

        shouldThrow<ChapterRefreshDeferred> { refresh(novel, source) }

        rowsFor(novel, "/c/4").map { it.page } shouldBe listOf("4")
    }

    /** A plugin whose page count parse falls back too low still serves the page after it. */
    @Test
    fun `a page count the next page disproves drops no page`() = runTest {
        val novel = storedPages(mark = 4L, last = 4)

        val _ = refresh(novel, listing(4, reported = 2))

        storedUrls(novel) shouldBe listOf("/c/1", "/c/2", "/c/3", "/c/4")
    }

    @Test
    fun `a page count the next page disproves keeps the stored count`() = runTest {
        val novel = storedPages(mark = 4L, last = 4)

        val _ = refresh(novel, listing(4, reported = 2))

        novels.getById(novel.id)!!.totalPages shouldBe 4L
    }

    @Test
    fun `a page count a probe disproved is not probed again`() = runTest {
        val novel = storedPages(mark = 4L, last = 4)
        val source = listing(4, reported = 2)
        val _ = refresh(novel, source)
        source.fetchedPages.clear()

        val _ = refresh(novels.getById(novel.id)!!, source)

        source.fetchedPages shouldBe listOf("4")
    }

    @Test
    fun `a disproved count the source stopped sending does not hide a later real shrink`() = runTest {
        val novel = storedPages(mark = 3L, last = 3)
        val _ = refresh(novel, listing(3, reported = 2))
        val _ = refresh(novels.getById(novel.id)!!, listing(3, reported = 3))

        shouldThrow<ChapterRefreshDeferred> { refresh(novels.getById(novel.id)!!, listing(2, reported = 2)) }

        storedUrls(novel) shouldBe listOf("/c/1", "/c/2", "/c/3")
    }

    @Test
    fun `the page a probe fetched is synced without fetching it again`() = runTest {
        val novel = storedPages(mark = 3L, last = 3)
        // The probed page also lists a chapter not stored yet, which only a sync of the probe's own fetch can add.
        val source = PagedSource(
            listOf(chapter("/c/1", 1.0)),
            mapOf(
                "2" to listOf(chapter("/c/2", 2.0)),
                "3" to listOf(chapter("/c/3", 3.0), chapter("/c/3b", 3.5)),
            ),
            totalPages = 2,
        )

        val _ = refresh(novel, source)

        source.fetchedPages shouldBe listOf("3")
        storedUrls(novel) shouldContain "/c/3b"
    }

    @ParameterizedTest
    @CsvSource("0", "1")
    fun `a walk stalled on page one preserves a known second page across refreshes`(reported: Int) = runTest {
        val novel = storedPages(mark = 1L, last = 2)
        val before = rowsFor(novel, "/c/2").single()
        repeat(2) {
            val _ = refresh(checkNotNull(novels.getById(novel.id)), listing(2, reported))
            val after = rowsFor(novel, "/c/2").single()
            after.id shouldBe before.id
            after.read shouldBe true
        }
    }

    @Test
    fun `a single page count the next page disproves keeps the later pages`() = runTest {
        val novel = storedPages(mark = 3L, last = 3)

        val _ = refresh(novel, listing(3, reported = 1))

        storedUrls(novel) shouldBe listOf("/c/1", "/c/2", "/c/3")
    }

    @Test
    fun `a failed probe is never evidence that a paged novel shrank`() = runTest {
        val novel = storedPages(mark = 3L, last = 3)
        val source = PagedSource(oneChapter, failingOnce = mutableSetOf("2"), totalPages = 1)

        shouldThrow<ChapterRefreshDeferred> { refresh(novel, source, recovery = ::recovery) }

        source.fetchedPages shouldBe listOf("2")
        novels.getById(novel.id)?.totalPages shouldBe 3L
        storedUrls(novel) shouldBe listOf("/c/1", "/c/2", "/c/3")
    }

    /** Read as a failed probe, it put every refresh off, so a novel that really shrank took no new chapter again. */
    @Test
    fun `a site saying the page after the last does not exist confirms the shorter listing`() = runTest {
        val novel = storedPages(mark = 4L, last = 4)
        val source = PagedSource(
            oneChapter,
            mapOf("2" to listOf(chapter("/c/2", 2.0), chapter("/c/4", 4.0)), "3" to listOf(chapter("/c/3", 3.0))),
            notFound = setOf("4"),
        )

        val _ = refresh(novel, source)

        rowsFor(novel, "/c/4").single().page shouldBe "2"
    }

    @Test
    fun `a missing list on the probe page cannot confirm a shrink`() = runTest {
        val novel = storedPages(mark = 3L, last = 3)
        val source = PagedSource(oneChapter, mapOf("2" to null), totalPages = 1)

        shouldThrow<ChapterRefreshDeferred> { refresh(novel, source, recovery = ::recovery) }

        novels.getById(novel.id)?.totalPages shouldBe 3L
        storedUrls(novel) shouldBe listOf("/c/1", "/c/2", "/c/3")
    }

    @Test
    fun `a page with only malformed entries cannot confirm a shrink`() = runTest {
        val novel = storedPages(mark = 3L, last = 3)
        val page = LnPluginHost.JSON.decodeFromString(SourcePage.serializer(), """{"chapters":[{"path":""}]}""")
        val source = PagedSource(oneChapter, mapOf("2" to checkNotNull(page.chapters)), totalPages = 1)

        shouldThrow<ChapterRefreshDeferred> { refresh(novel, source, recovery = ::recovery) }

        novels.getById(novel.id)?.totalPages shouldBe 3L
        storedUrls(novel) shouldBe listOf("/c/1", "/c/2", "/c/3")
    }

    /** The one answer that does confirm a shrink, so the tests above fail for the page they name. */
    @Test
    fun `an empty page after the last sets aside the chapters past it`() = runTest {
        val novel = storedPages(mark = 3L, last = 3)
        val source = PagedSource(oneChapter, mapOf("2" to emptyList()), totalPages = 1)

        val _ = refresh(novel, source, recovery = ::recovery)

        storedUrls(novel) shouldBe listOf("/c/1")
        val kept = ReleaseLedger(database).rows(StoredType.NOVELS, novel.id).filter { it.since != null }
        kept.map { it.url }.sorted() shouldBe listOf("/c/2", "/c/3")
    }

    /** The rewrite is on a page after the first, which an ordinary refresh does not open. */
    @Test
    fun `a chapter whose link changed on a later page keeps its row and its read mark`() = runTest {
        val novel = storedPages(mark = 3L, last = 3)
        val before = rowsFor(novel, "/c/3").single()
        val source = PagedSource(
            oneChapter,
            mapOf(
                "2" to listOf(chapter("/c/2", 2.0)),
                "3" to listOf(chapter("/moved/3", 3.0), chapter("/c/4", 4.0)),
            ),
            totalPages = 3,
        )

        val new = refresh(novel, source, recovery = ::recovery).newChapters.map { it.url }

        new shouldBe listOf("/c/4")
        val moved = rowsFor(novel, "/moved/3").single()
        (moved.id to moved.read) shouldBe (before.id to true)
        rowsFor(novel, "/c/4").single().read shouldBe false
    }

    @Test
    fun `a novel that shrank to one page keeps unaccounted chapters`() = runTest {
        val novel = storedPages(mark = 3L, last = 3)

        val source = PagedSource(oneChapter, mapOf("2" to emptyList()), totalPages = 1)
        shouldThrow<ChapterRefreshDeferred> { refresh(novel, source) }

        storedUrls(novel) shouldBe listOf("/c/1", "/c/2", "/c/3")
    }

    @Test
    fun `a refresh that drops nothing fetches no page past the source's last`() = runTest {
        val novel = threeStoredPages()
        val source = pagesThrough(3)

        val _ = refresh(novel, source)

        source.fetchedPages shouldBe listOf("3")
    }

    /** A newest-first source: the release that pushes the list onto a second page lands on the first. */
    @Test
    fun `a novel that grows a second page reports the new chapter on its first`() = runTest {
        val novel = storedNovel()
        storedChapter(novel, "/c/1", 1.0, read = false)
        storedChapter(novel, "/c/2", 2.0, read = false)
        val source = PagedSource(
            listOf(chapter("/c/3", 3.0), chapter("/c/2", 2.0)),
            mapOf("2" to listOf(chapter("/c/1", 1.0))),
        )

        refresh(novel, source).newChapters.map { it.url } shouldBe listOf("/c/3")
    }

    @Test
    fun `a chapter added to the previously last page is reported with the page that opened after it`() = runTest {
        val novel = threeStoredPages()
        val source = PagedSource(
            listOf(chapter("/c/1", 1.0)),
            mapOf(
                "2" to listOf(chapter("/c/2", 2.0)),
                "3" to listOf(chapter("/c/3", 3.0), chapter("/c/3.5", 3.5)),
                "4" to listOf(chapter("/c/4", 4.0)),
            ),
        )

        refresh(novel, source).newChapters.map { it.url } shouldBe listOf("/c/3.5", "/c/4")
    }

    @Test
    fun `the back catalogue on an opened novel's last page is not reported as new`() = runTest {
        val opened = open(twoPages)
        val _ = novels.update(NovelUpdate(opened.id) { favoriteAt = Instant.fromEpochMilliseconds(0L) })

        refresh(novels.getById(opened.id)!!, twoPages).newChapters shouldBe emptyList()
    }

    @Test
    fun `a new chapter on the viewed middle page is reported`() = runTest {
        val novel = threeStoredPages()
        val source = PagedSource(
            listOf(chapter("/c/1", 1.0)),
            mapOf("2" to listOf(chapter("/c/2", 2.0), chapter("/c/2.5", 2.5)), "3" to listOf(chapter("/c/3", 3.0))),
        )

        refresh(novel, source, viewedPage = 2L).newChapters.map { it.url } shouldBe listOf("/c/2.5")
    }

    @Test
    fun `an opened novel is stored outside the library`() = runTest {
        novels.getById(open(PagedSource(oneChapter)).id)!!.favorite shouldBe false
    }

    @Test
    fun `an opened novel is stored with its chapters`() = runTest {
        val novel = open(PagedSource(oneChapter))

        chapters.getByNovelId(novel.id).map { it.url } shouldBe listOf("/c/1")
    }

    @Test
    fun `an opened paged novel's first page is stored as page one`() = runTest {
        val novel = open(PagedSource(oneChapter, mapOf("2" to listOf(chapter("/c/2", 2.0)))))

        chapters.getByNovelId(novel.id).map { it.page } shouldBe listOf("1")
    }

    @Test
    fun `opening a novel twice reuses its row`() = runTest {
        val first = open(PagedSource(oneChapter))

        open(PagedSource(oneChapter)).id shouldBe first.id
    }

    private companion object {
        const val COVER = "https://src.example/cover.jpg"
    }

    /** A plugin that sends no chapters with the details serves every page, the first included, through parsePage. */
    private fun detailsWithoutChapters(
        vararg pages: List<ChapterItem>,
        failingOnce: MutableSet<String> = mutableSetOf(),
    ) =
        PagedSource(
            emptyList(),
            pages.withIndex().associate { (i, page) -> "${i + 1}" to page },
            totalPages = pages.size,
            failingOnce = failingOnce,
        )

    @Test
    fun `a novel whose details list no chapters advances over its new pages`() = runTest {
        val novel = storedPages(mark = 2L, last = 2)
        val source = detailsWithoutChapters(oneChapter, listOf(chapter("/c/2", 2.0)), listOf(chapter("/c/3", 3.0)))

        refresh(novel, source).newChapters.map { it.url } shouldBe listOf("/c/3")

        novels.getById(novel.id)!!.totalPages shouldBe 3L
    }

    @Test
    fun `a missing first page does not hold back the pages after it`() = runTest {
        val novel = storedPages(mark = 2L, last = 2)
        val source = detailsWithoutChapters(
            oneChapter,
            listOf(chapter("/c/2", 2.0)),
            listOf(chapter("/c/3", 3.0)),
            failingOnce = mutableSetOf("1"),
        )

        val _ = refresh(novel, source)

        novels.getById(novel.id)!!.totalPages shouldBe 3L
        storedUrls(novel) shouldBe listOf("/c/1", "/c/2", "/c/3")
    }

    @ParameterizedTest
    @CsvSource("/c/3, 6.0", "/moved, 3.0")
    fun `a page that will not load holds back only the chapter in doubt`(url: String, number: Double) = runTest {
        val novel = storedPages(mark = 3L, last = 3)
        val before = rowsFor(novel, "/c/3").single()
        val source = PagedSource(
            oneChapter,
            mapOf("2" to emptyList(), "3" to listOf(chapter(url, number), chapter("/c/2", 2.0), chapter("/c/7", 7.0))),
        )

        refresh(novel, source).newChapters.map { it.url } shouldBe listOf("/c/7")

        rowsFor(novel, "/c/3").single().run { Triple(id, name, read) } shouldBe Triple(before.id, before.name, true)
        storedUrls(novel) shouldBe listOf("/c/1", "/c/2", "/c/3", "/c/7")
    }

    @Test
    fun `a list with a malformed entry still refreshes when a chapter is renumbered`() = runTest {
        val novel = storedNovel()
        storedChapter(novel, "/c/1", 1.0, read = true)
        val listed = LnPluginHost.JSON.decodeFromString(
            SourcePage.serializer(),
            """{"chapters":[{"name":"Chapter 5","path":"/c/1"},{"name":"Chapter 6","path":"/c/6"},{"path":""}]}""",
        ).chapters!!

        refresh(novel, PagedSource(listed)).newChapters.map { it.url } shouldBe listOf("/c/6")

        rowsFor(novel, "/c/1").single().read shouldBe true
    }

    @Test
    fun `a source that stops using pages can confirm its one page`() = runTest {
        val novel = storedPages(mark = 3L, last = 3)
        val all = PagedSource((1..4).map { chapter("/c/$it", it.toDouble()) }, totalPages = 1)
        val source = object : NovelSource by all {
            override suspend fun parsePage(novelPath: String, page: String): SourceNovel? = null
        }

        refresh(novel, source).newChapters.map { it.url } shouldBe listOf("/c/4")

        novels.getById(novel.id)!!.totalPages shouldBe 1L
        rowsFor(novel, "/c/3").single().read shouldBe true
    }

    private fun chapter(path: String, number: Double) = ChapterItem(
        name = "Chapter $number",
        path = path,
        chapterNumber = number,
    )

    /** Counts the writes that store a next-update prediction. */
    private class RecordingNovelRepository(private val real: NovelRepository) : NovelRepository by real {
        var predictions = 0

        override suspend fun update(update: NovelUpdate): Boolean {
            if (update.nextUpdate != null) predictions++
            return real.update(update)
        }
    }
}

/** [inner] with its lock hold counted, so a test can tell what ran inside it; [rowsNow] is read as the hold ends. */
private class LockedSource(
    private val inner: NovelSource,
    private val rowsNow: suspend () -> Int,
) : NovelSource by inner,
    LockedSeriesSource {
    var parsedInside = false
    var rowsAtRelease = -1
    val parsedPaths = mutableListOf<String>()
    val lockedPaths = mutableListOf<String>()
    private var holds = 0

    override suspend fun <T> locked(novelPath: String, block: suspend () -> T): T {
        holds++
        lockedPaths += novelPath
        try {
            return block()
        } finally {
            rowsAtRelease = rowsNow()
            holds--
        }
    }

    override suspend fun parseNovel(novelPath: String) = inner.parseNovel(novelPath).also {
        parsedInside = holds > 0
        parsedPaths += novelPath
    }
}
