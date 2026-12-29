package reikai.domain.download

import android.content.Context
import android.util.AtomicFile
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.data.download.DownloadCache
import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.data.download.DownloadProvider
import eu.kanade.tachiyomi.source.online.HttpSource
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.unmockkConstructor
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import reikai.data.chapter.ChapterFiles
import reikai.data.chapter.DownloadReleases
import reikai.data.chapter.FileBinding
import reikai.data.chapter.ReleaseLedger
import reikai.data.chapter.ReleaseTransfers
import reikai.domain.chapter.ChapterRecovery
import reikai.domain.chapter.ChapterReview
import reikai.domain.chapter.ChapterSyncConformanceTest.Listed
import reikai.domain.chapter.ChapterSyncConformanceTest.Type
import reikai.domain.chapter.RecoveryDownloads
import reikai.domain.chapter.noHiddenCarry
import reikai.domain.novel.NovelPreferences
import reikai.domain.novel.model.Novel
import reikai.domain.recovery.FakeRecoveryPurge
import reikai.novel.download.NovelDownloadCache
import reikai.novel.download.NovelDownloadManager
import reikai.novel.download.NovelDownloadProvider
import reikai.storage.IN_FLIGHT_SUFFIX
import reikai.util.resetVirtualDispatchers
import reikai.util.stubUniFileStatics
import reikai.util.testAppScope
import reikai.util.unstubUniFileStatics
import reikai.util.virtualDispatchers
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.data.Database
import tachiyomi.data.DatabaseBindings
import tachiyomi.domain.download.service.DownloadPreferences
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.domain.storage.service.StorageManager
import java.io.File
import java.io.IOException

class RecoveryDownloadIndexTest {
    @TempDir
    lateinit var root: File

    @TempDir
    lateinit var index: File

    private val context by lazy { mockk<Context>(relaxed = true) { every { cacheDir } returns index } }
    private val directory by lazy { checkNotNull(UniFile.fromFile(root)) }
    private val storage by lazy {
        mockk<StorageManager> {
            every { getDownloadsDirectory() } returns directory
            every { getNovelDownloadsDirectory() } returns directory
            every { changes } returns MutableSharedFlow()
        }
    }
    private val site = mockk<HttpSource> {
        every { id } returns 1L
        every { this@mockk.toString() } returns "src"
    }
    private val sources = mockk<SourceManager> {
        coEvery { getOrStub(1L) } returns site
        coEvery { getOnlineSources() } returns listOf(site)
        coEvery { getAll() } returns listOf(site)
        coEvery { getStubSources() } returns emptyList()
    }
    private val prefs = InMemoryPreferenceStore()
    private val names = LibraryPreferences(prefs).apply { enableChapterNameHash.set(true) }
    private val interval = DownloadPreferences(prefs).apply { downloadIndexRenewHours.set(DownloadIndexRules.MANUAL) }
    private val manga by lazy { DownloadProvider(context, storage, names) }
    private val novels by lazy { NovelDownloadProvider(context, storage, manga, names, NovelPreferences(prefs)) }

    @BeforeEach
    fun setup() {
        virtualDispatchers()
        stubUniFileStatics()
        stubChapterFileUris()
        mockkConstructor(AtomicFile::class)
        every { anyConstructed<AtomicFile>().baseFile } returns File(index, "cache")
        every { anyConstructed<AtomicFile>().delete() } returns Unit
        every { anyConstructed<AtomicFile>().startWrite() } throws IOException("not on the JVM")
    }

    @AfterEach
    fun teardown() {
        unmockkConstructor(AtomicFile::class)
        unstubUniFileStatics()
        resetVirtualDispatchers()
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a shared unfinished legacy name blocks a distinct hashed download without counting twice`(
        type: Type,
    ) = runTest {
        val guard = openDownloadGuard()
        val scope = testAppScope()
        val mangaIndex by lazy { DownloadCache(scope, context, manga, sources, storage, interval, guard) }
        val novelIndex by lazy { NovelDownloadCache(scope, context, storage, novels, interval, guard) }
        fun name(hash: Boolean) = when (type) {
            Type.MANGA -> manga.getChapterDirName("Chapter", null, "/live", enableChapterNameHash = hash)
            Type.NOVEL -> novels.chapterFileName("Chapter", "/live", enableChapterNameHash = hash)
        }
        fun badge() = when (type) {
            Type.MANGA -> mangaIndex.isChapterDownloaded("Chapter", null, "/live", "Book", 1)
            Type.NOVEL -> novelIndex.isChapterDownloaded("src", "Book", "Chapter", "/live")
        }
        val legacy = name(false)
        val reserved = DownloadReservations(mapOf("1" to "src"), mapOf("src/book" to setOf(legacy)))
        every { guard.reservations(any()) } returns flowOf(reserved)
        val folder = File(root, "src/Book").apply { mkdirs() }
        val suffix = when (type) {
            Type.MANGA -> ".cbz"
            Type.NOVEL -> ""
        }
        File(folder, name(true) + suffix).writeText("complete")
        val partial = File(folder, legacy + IN_FLIGHT_SUFFIX)
        partial.writeText("in progress")
        val _ = badge()
        advanceUntilIdle()
        badge() shouldBe false
        val count = when (type) {
            Type.MANGA -> mangaIndex.getDownloadCount(Manga.create().copy(source = 1, title = "Book"))
            Type.NOVEL -> novelIndex.getDownloadCount(Novel.create().copy(source = "src", title = "Book"))
        }
        count shouldBe 1

        partial.renameTo(File(folder, "unrelated$IN_FLIGHT_SUFFIX")) shouldBe true
        when (type) {
            Type.MANGA -> mangaIndex.invalidateCache()
            Type.NOVEL -> novelIndex.invalidate()
        }
        advanceUntilIdle()
        badge() shouldBe true
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `manual index follows a completed transfer and removal after undo`(type: Type) = runTest {
        val scope = testAppScope()
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        try {
            Database.Schema.create(driver).await()
            driver.execute(null, "PRAGMA foreign_keys = ON", 0).await()
            val db = DatabaseBindings.providesDatabase(driver)
            type.seed(driver)
            val _ = type.sync(db, Listed("/old", 1.0, name = "Chapter 1"))
            val format = type.contentType
            val ledger = ReleaseLedger(db)
            val transfers = ReleaseTransfers(ledger)
            val releases = DownloadReleases(db)
            val row = ledger.rows(format, 1).single()
            val chapter = releases.all(format, listOf(row.owner)).single()
            val guard = ChapterFileGuard(context, releases, manga, novels, sources, storage)
            val mangaIndex by lazy { DownloadCache(scope, context, manga, sources, storage, interval, guard) }
            val novelIndex by lazy { NovelDownloadCache(scope, context, storage, novels, interval, guard) }
            val mangaQueue = mockk<DownloadManager> {
                every { isQueueRestored } returns true
                every { getQueuedDownloadOrNull(any()) } returns null
            }
            val novelQueue = mockk<NovelDownloadManager> {
                every { isQueueRestored } returns true
                every { queueState } returns MutableStateFlow(emptyList())
            }
            val downloads = RecoveryDownloads(
                context, storage, guard, ledger, transfers, {
                    mangaQueue
                }, { novelQueue }, { mangaIndex }, { novelIndex },
            )
            val recovery = ChapterRecovery(ledger, transfers, downloads, noHiddenCarry(), mockk())
            val review = ChapterReview(ledger, transfers, downloads, recovery, FakeRecoveryPurge(), mockk())
            fun indexed(url: String) = when (type) {
                Type.MANGA -> mangaIndex.isChapterDownloaded(row.name, null, url, row.title, 1)
                Type.NOVEL -> novelIndex.isChapterDownloaded(row.source, row.title, row.name, url)
            }
            fun count() = when (type) {
                Type.MANGA -> mangaIndex.getDownloadCount(Manga.create().copy(source = 1, title = row.title))
                Type.NOVEL -> novelIndex.getDownloadCount(Novel.create().copy(source = row.source, title = row.title))
            }
            val suffix = when (type) {
                Type.MANGA -> ".cbz"
                Type.NOVEL -> ""
            }
            fun path(url: String) = "src/${row.title}/${guard.primary(format, chapter.copy(url = url))}$suffix"
            val from = path(row.url)
            val to = path("/new")
            File(root, from).apply { parentFile!!.mkdirs() }.writeText("chapter")
            val _ = count()
            advanceUntilIdle()
            indexed(row.url) shouldBe true
            indexed("/new") shouldBe false

            val proof = ChapterFiles(context, directory).proof(from)
            val file = FileBinding(directory.uri.toString(), from, to, proof)
            val id = ledger.retain(format, row, at = 100, confirm = false)
            val retained = ledger.rows(format, row.owner).single()
            ledger.atomic {
                val _ = ledger.link(format, retained, "/new", null, "batch", 200, false, false, file)
                transfers.queue(id, 1, file, undo = false)
            }
            downloads.finish(format, row.owner, id, fresh = true)
            advanceUntilIdle()
            indexed(row.url) shouldBe false
            indexed("/new") shouldBe true

            review.undo(review.moves().first().single())
            advanceUntilIdle()
            count() shouldBe 1
            indexed("/new") shouldBe false
            indexed(row.url) shouldBe false
            val item = review.inspect(format, row.owner, row.id, checkNotNull(retained.since))
            item.downloaded shouldBe true
            review.remove(item, files = true)
            advanceUntilIdle()
            count() shouldBe 0
        } finally {
            scope.cancel()
            driver.close()
        }
    }
}
