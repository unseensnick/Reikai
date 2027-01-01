package reikai.domain.download

import android.content.Context
import android.util.AtomicFile
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.data.download.DownloadCache
import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.data.download.DownloadProvider
import eu.kanade.tachiyomi.data.download.model.Download
import eu.kanade.tachiyomi.source.online.HttpSource
import eu.kanade.tachiyomi.ui.reader.model.ReaderChapter
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.unmockkConstructor
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.ValueSource
import reikai.data.chapter.ChapterFiles
import reikai.data.chapter.DownloadReleases
import reikai.data.chapter.FileBinding
import reikai.data.chapter.ReleaseLedger
import reikai.data.chapter.ReleaseTransfers
import reikai.data.chapter.VerifiedLink
import reikai.data.chapter.verifiedPredecessors
import reikai.data.novel.NovelChapterRepositoryImpl
import reikai.data.readinglog.ReadingLogRepositoryImpl
import reikai.domain.chapter.ChapterRecovery
import reikai.domain.chapter.ChapterReview
import reikai.domain.chapter.ChapterSyncConformanceTest.Listed
import reikai.domain.chapter.ChapterSyncConformanceTest.Type
import reikai.domain.chapter.RecoveryDownloads
import reikai.domain.chapter.RecoveryOptions
import reikai.domain.chapter.RecoveryPreferences
import reikai.domain.chapter.ReleaseCandidate
import reikai.domain.chapter.RemoteListing
import reikai.domain.chapter.SyncedChapter
import reikai.domain.chapter.noHiddenCarry
import reikai.domain.library.contentType
import reikai.domain.novel.NovelPreferences
import reikai.domain.novel.model.Novel
import reikai.domain.recovery.FakeRecoveryPurge
import reikai.novel.download.NovelDownload
import reikai.novel.download.NovelDownloadCache
import reikai.novel.download.NovelDownloadManager
import reikai.novel.download.NovelDownloadProvider
import reikai.presentation.recents.EmittingPreferenceStore
import reikai.storage.IN_FLIGHT_SUFFIX
import reikai.storage.PARKED_PREFIX
import reikai.util.resetVirtualDispatchers
import reikai.util.stubUniFileStatics
import reikai.util.testAppScope
import reikai.util.unstubUniFileStatics
import reikai.util.virtualDispatchers
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.data.Database
import tachiyomi.data.DatabaseBindings
import tachiyomi.data.chapter.ChapterRepositoryImpl
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.download.service.DownloadPreferences
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.domain.storage.service.StorageManager
import java.io.File
import java.io.IOException
import kotlin.time.Instant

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
    fun `two rewrites and their undos keep the live hash separate from a retained legacy file`(type: Type) = runTest {
        withCopies(type) {
            rewrite("/a", "https://reader.test/a")
            rewrite("https://reader.test/a", "https://reader.test/b")
            open("https://reader.test/b") shouldBe "live"
            review.undo(review.moves().first().single())
            open("https://reader.test/a") shouldBe "live"
            review.undo(review.moves().first().single())
            open("/a") shouldBe "live"
            legacy.readText() shouldBe "retained"
        }
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `restoring the old address opens both releases independently and undo recovers the original`(
        type: Type,
    ) = runTest {
        withCopies(type) {
            val old = ledger.rows(format, 1).single { it.url == "/gone" }
            val item = review.inspect(format, 1, old.id, checkNotNull(old.since))
            review.link(item, old)
            open("/gone") shouldBe "retained"
            open("/a") shouldBe "live"
            review.undo(review.moves().first().single())
            legacy.readText() shouldBe "retained"
            open("/a") shouldBe "live"
        }
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `deleting and downloading either release after restoration cannot recreate their shared name`(
        type: Type,
    ) = runTest {
        withCopies(type) {
            val old = ledger.rows(format, 1).single { it.url == "/gone" }
            review.link(review.inspect(format, 1, old.id, checkNotNull(old.since)), old)
            downloadAgain("/a", "replacement")
            open("/gone") shouldBe "retained"
            downloadAgain("/gone", "returned")
            open("/gone") shouldBe "returned"
            open("/a") shouldBe "replacement"
            legacy.exists() shouldBe false
        }
    }

    @Test
    fun `a folder occupying the CBZ destination blocks both relocation and undo`() = runTest {
        withCopies(Type.MANGA) {
            val next = "https://reader.test/a"
            val name = manga.getChapterDirName("Chapter 5", null, next, enableChapterNameHash = true)
            val conflict = File(legacy.parentFile, name)
            conflict.mkdir() shouldBe true
            shouldThrow<IllegalStateException> { rewrite("/a", next) }
            conflict.delete() shouldBe true
            open("/a") shouldBe "live"

            val old = ledger.rows(format, 1).single { it.url == "/gone" }
            review.link(review.inspect(format, 1, old.id, checkNotNull(old.since)), old)
            val folder = File(legacy.parentFile, legacy.nameWithoutExtension)
            folder.mkdir() shouldBe true
            shouldThrow<IllegalStateException> { review.undo(review.moves().first().single()) }
            folder.delete() shouldBe true
            open("/gone") shouldBe "retained"
            open("/a") shouldBe "live"
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `the manga reader follows verified links without replacing unsaved progress`(twice: Boolean) = runTest {
        withCopies(Type.MANGA) {
            val chapters = ChapterRepositoryImpl(db)
            val previous = checkNotNull(chapters.getChapterByUrlAndMangaId("/a", 1))
            val reader = ReaderChapter(previous.copy(lastPageRead = 12))
            val manager = DownloadManager(
                context = context,
                provider = manga,
                cache = mockk(),
                getCategories = mockk(),
                sourceManager = sources,
                getManga = mockk(),
                getChapter = mockk {
                    coEvery { await(previous.id) } coAnswers { chapters.getChapterById(previous.id) }
                },
                downloadPreferences = interval,
                downloader = mockk(),
                pendingDeleter = mockk(),
                sourceTitles = mockk(),
                getChaptersByMangaId = mockk(),
                fileGuard = guard,
            )
            val owner = Manga.create().copy(id = 1, source = 1, title = "T")
            val via = "https://reader.test/a"
            val next = "https://reader.test/b"
            if (twice) rewrite(previous.url, via)
            rewrite(if (twice) via else previous.url, next)
            val access = manager.readerAccess(owner, reader)
            access.readable(previous.id) shouldBe true
            reader.chapter.url shouldBe next
            reader.chapter.lastPageRead shouldBe 12
            val unrelated = previous.copy(url = "/unrelated")
            guard.readerAccess(format, owner.downloadOwner(), unrelated, { it.downloadRelease() }) {
                chapters.getChapterById(it)
            } shouldBe null
        }
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a competing download shows a separate unread listing until the user links the verified original`(
        type: Type,
    ) = runTest {
        withCopies(type, confirmed = true) {
            val original = ledger.rows(format, 1).single { it.url == "/gone" }
            val replacement = File(root, "replacement").apply { mkdirs() }
            val next = checkNotNull(UniFile.fromFile(replacement))
            every { storage.getDownloadsDirectory() } returns next
            every { storage.getNovelDownloadsDirectory() } returns next
            val conflict = File(replacement, legacy.relativeTo(root).path)
            conflict.parentFile!!.mkdirs()
            conflict.writeText("different")
            refresh()
            ledger.rows(format, 1).single { it.id == original.id }.since shouldBe original.since
            conflict.readText() shouldBe "different"
            conflict.delete() shouldBe true
            refresh()
            val interim = ledger.rows(format, 1).single { it.url == "/gone" && it.since == null }
            interim.read shouldBe false
            every { storage.getDownloadsDirectory() } returns directory
            every { storage.getNovelDownloadsDirectory() } returns directory
            val item = review.inspect(format, 1, original.id, checkNotNull(original.since))
            item.downloaded shouldBe true
            review.link(item, item.candidates.single { it.id == interim.id })
            val active = ledger.rows(format, 1).single { it.url == "/gone" && it.since == null }
            active.id shouldBe original.id
            active.since shouldBe null
            active.read shouldBe true
            open("/gone") shouldBe "retained"
            open("/a") shouldBe "live"
            review.undo(review.moves().first().single())
            ledger.rows(format, 1).single { it.id == original.id }.since shouldBe original.since
            legacy.readText() shouldBe "retained"
            open("/a") shouldBe "live"
        }
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `cancelling the screen after commit finishes the verified file transfer`(type: Type) = runTest {
        withCopies(type) {
            rewrite("/a", "https://reader.test/a")
            val screen = launch { repair(coroutineContext.job) }
            screen.join()
            screen.isCancelled shouldBe true
            ledger.pending() shouldBe emptyList()
            open("https://READER.test/a") shouldBe "live"
            legacy.readText() shouldBe "retained"
        }
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `failed downloads allow a verified repair but queued work still blocks it`(type: Type) = runTest {
        withCopies(type) {
            val old = "https://reader.test/a"
            rewrite("/a", old)
            val row = ledger.rows(format, 1).single { it.url == old }
            val current = Manga.create().copy(id = 1, source = 1, title = "T")
            val job = Download(
                site,
                current,
                Chapter.create().copy(id = row.id, mangaId = 1, url = old),
            )
            job.status = Download.State.QUEUE
            val novel = NovelDownload(1, row.id, old)
            val jobs = MutableStateFlow(listOf(novel))
            every { mangaQueue.getQueuedDownloadOrNull(row.id) } returns job
            every { novelQueue.queueState } returns jobs
            repair()
            ledger.rows(format, 1).single { it.id == row.id }.url shouldBe old
            job.status = Download.State.ERROR
            jobs.value = listOf(novel.copy(state = NovelDownload.State.ERROR))
            repair()
            ledger.rows(format, 1).single { it.id == row.id }.url shouldBe "https://READER.test/a"
            open("https://READER.test/a") shouldBe "live"
        }
    }

    @Test
    fun `only an unbroken sequence back from the live address authorizes former links`() {
        val last = VerifiedLink(3, "/c", "/d")
        val first = VerifiedLink(1, "/a", "/b")
        val all = listOf(last, VerifiedLink(2, "/b", "/c"), first)
        all.verifiedPredecessors("/d", 3) shouldBe setOf("/a", "/b", "/c")
        all.verifiedPredecessors("/d", 4) shouldBe emptySet()
        all.verifiedPredecessors("/x", 3) shouldBe emptySet()
        listOf(last, first).verifiedPredecessors("/d", 3) shouldBe setOf("/c")
        listOf(last, VerifiedLink(2, "/b", "/x")).verifiedPredecessors("/d", 3) shouldBe setOf("/c")
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a rejected reversal breaks an earlier chain of verified download links`(type: Type) = runTest {
        withCopies(type) {
            val via = "https://reader.test/a"
            val next = "https://reader.test/b"
            val owner = checkNotNull(guard.owner(format, 1))
            val id = ledger.rows(format, 1).single { it.url == "/a" }.id
            rewrite("/a", via)
            rewrite(via, next)
            guard.verifiedMove(format, owner, id, "/a", next) shouldBe true
            guard.verifiedMove(format, owner, id, via, next) shouldBe true
            guard.verifiedMove(format, owner, id, "/gone", next) shouldBe false
            rewrite(next, via)
            review.undo(review.moves().first().single())
            guard.verifiedMove(format, owner, id, via, next) shouldBe false
            guard.verifiedMove(format, owner, id, "/a", next) shouldBe false
            open(next) shouldBe "live"
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `a failed job can set aside its partial folder for a verified repair`(hashed: Boolean) = runTest {
        names.enableChapterNameHash.set(hashed)
        withDatabase(Type.MANGA) {
            val old = "https://reader.test/a"
            val _ = Type.MANGA.sync(db, Listed(old, 5.0, name = "Chapter 5"))
            val chapter = checkNotNull(ChapterRepositoryImpl(db).getChapterByUrlAndMangaId(old, 1))
            val job = Download(site, Manga.create().copy(id = 1, source = 1, title = "T"), chapter)
            every { mangaQueue.getQueuedDownloadOrNull(chapter.id) } returns job
            val base = manga.getChapterDirName(chapter.name, chapter.scanlator, old)
            val partial = File(root, "src/T/$base$IN_FLIGHT_SUFFIX").apply { mkdirs() }
            val page = File(partial, "001.jpg").apply { writeText("partly downloaded") }
            val other = File(root, "src/T/Other$IN_FLIGHT_SUFFIX/002.jpg")
            other.parentFile!!.mkdirs()
            other.writeText("other")
            job.status = Download.State.DOWNLOADING
            repair()
            ledger.rows(format, 1).single().url shouldBe old
            job.status = Download.State.ERROR
            every { storage.getDownloadsDirectory() } throws SecurityException("Permission denied")
            repair()
            ledger.rows(format, 1).single().url shouldBe old
            page.readText() shouldBe "partly downloaded"
            every { storage.getDownloadsDirectory() } returns directory
            repair()
            ledger.rows(format, 1).single().url shouldBe "https://READER.test/a"
            partial.exists() shouldBe false
            val kept = partial.parentFile!!.listFiles()!!.single { it.name.startsWith(PARKED_PREFIX) }
            File(kept, "001.jpg").readText() shouldBe "partly downloaded"
            other.readText() shouldBe "other"
        }
    }

    @Test
    fun `a cleared job can repair its link only after the last page writer exits`() = runTest {
        withDatabase(Type.MANGA) {
            val old = "https://reader.test/a"
            val _ = Type.MANGA.sync(db, Listed(old, 5.0, name = "Chapter 5"))
            val chapter = checkNotNull(ChapterRepositoryImpl(db).getChapterByUrlAndMangaId(old, 1))
            val base = manga.getChapterDirName(chapter.name, chapter.scanlator, old)
            val partial = File(root, "src/T/$base$IN_FLIGHT_SUFFIX").apply { mkdirs() }
            val page = File(partial, "001.jpg").apply { writeText("unfinished") }
            every { mangaQueue.isWriting(chapter.id) } returns true
            repair()
            ledger.rows(format, 1).single().url shouldBe old
            page.readText() shouldBe "unfinished"
            every { mangaQueue.isWriting(chapter.id) } returns false
            repair()
            ledger.rows(format, 1).single().url shouldBe "https://READER.test/a"
            partial.exists() shouldBe false
            val kept = partial.parentFile!!.listFiles()!!.single { it.name.startsWith(PARKED_PREFIX) }
            File(kept, "001.jpg").readText() shouldBe "unfinished"
        }
    }

    @Test
    fun `a retry frees only a parked attempt whose pages it reproduced`() = runTest {
        val files = ChapterFiles(context, directory)
        val path = "src/T/Chapter$IN_FLIGHT_SUFFIX"
        val folder = File(root, path).apply { mkdirs() }
        File(folder, "001.jpg").writeText("old")
        files.parkPartial(path, 4)
        val parked = File(folder.parentFile, ChapterFiles.partialName(4))
        folder.mkdirs()
        val retry = File(folder, "001.jpg").apply { writeText("new") }
        shouldThrow<IOException> { files.removeCopiedPartial(path, 4) }
        File(parked, "001.jpg").readText() shouldBe "old"
        retry.writeText("old")
        File(folder, "002.jpg").writeText("more")
        files.removeCopiedPartial(path, 4)
        parked.exists() shouldBe false
        retry.readText() shouldBe "old"
    }

    @Test
    fun `an empty failed folder is recoverable but a shared name cannot authorize the move`() = runTest {
        names.enableChapterNameHash.set(false)
        withDatabase(Type.MANGA) {
            val old = "https://reader.test/a"
            val chapter = Listed(old, 5.0, name = "Chapter 5")
            val other = chapter.copy(url = "/other")
            val _ = Type.MANGA.sync(db, chapter, other)
            val row = checkNotNull(ChapterRepositoryImpl(db).getChapterByUrlAndMangaId(old, 1))
            val job = Download(site, Manga.create().copy(id = 1, source = 1, title = "T"), row)
            every { mangaQueue.getQueuedDownloadOrNull(row.id) } returns job
            job.status = Download.State.ERROR
            val base = manga.getChapterDirName(row.name, row.scanlator, old)
            val partial = File(root, "src/T/$base$IN_FLIGHT_SUFFIX").apply { mkdirs() }
            repair()
            ledger.rows(format, 1).single { it.id == row.id }.url shouldBe old
            partial.exists() shouldBe true
            // Remove the name collision without asking the no-recovery harness to delete a release.
            val _ = Type.MANGA.sync(db, chapter, other.copy(name = "Chapter 5: Other"))
            repair()
            ledger.rows(format, 1).single { it.id == row.id }.url shouldBe "https://READER.test/a"
            partial.exists() shouldBe false
            partial.parentFile!!.listFiles()!!.toList() shouldBe emptyList<File>()
        }
    }

    private fun insertCard(isIn: Boolean) {
        every { storage.getDownloadsDirectory() } returns directory.takeIf { isIn }
        every { storage.getNovelDownloadsDirectory() } returns directory.takeIf { isIn }
    }

    private fun chapters(site: String) =
        listOf("Dawn", "Dusk", "Rain").mapIndexed { i, title ->
            Listed("/$site/${i + 1}", i + 1.0, name = "Chapter ${i + 1}: $title")
        }.toTypedArray()

    /** The card was out for the refresh that saw the links change, and reading another source marked one meanwhile. */
    @ParameterizedTest
    @EnumSource(Type::class)
    fun `chapters whose links changed with the card out reconnect with their downloads once it is back`(
        type: Type,
    ) = runTest {
        names.enableChapterNameHash.set(false)
        withDatabase(type) { driver ->
            val _ = list(*chapters("old"))
            val ids = chapters("old").map { live(it.url).id }
            download("/old/1", "saved")
            type.markRead(driver, "/old/1")

            insertCard(false)
            val _ = list(*chapters("new"))
            type.markRead(driver, "/new/2")
            visit(live("/new/2").id)
            insertCard(true)
            val _ = list(*chapters("new"))

            chapters("new").map { live(it.url).id } shouldBe ids
            chapters("new").map { live(it.url).read } shouldBe listOf(true, true, false)
            live("/new/2").let { it.visits to it.sessions } shouldBe (1L to 1L)
            open("/new/1") shouldBe "saved"
        }
    }

    /** Each change leaves a stand-in, and the first one's file must not be lost between them. */
    @ParameterizedTest
    @EnumSource(Type::class)
    fun `chapters whose links changed twice with the card out reconnect with their downloads`(type: Type) = runTest {
        names.enableChapterNameHash.set(false)
        withDatabase(type) { driver ->
            val _ = list(*chapters("old"))
            val ids = chapters("old").map { live(it.url).id }
            download("/old/1", "saved")
            type.markRead(driver, "/old/1")

            insertCard(false)
            val _ = list(*chapters("new"))
            type.markRead(driver, "/new/2")
            val _ = list(*chapters("third"))
            insertCard(true)
            repeat(2) { val _ = list(*chapters("third")) }

            chapters("third").map { live(it.url).id } shouldBe ids
            chapters("third").map { live(it.url).read } shouldBe listOf(true, true, false)
            open("/third/1") shouldBe "saved"
        }
    }

    /** Linked by hand before a refresh could, which the file's two owners used to refuse. */
    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a downloaded chapter waiting for the card can be linked by hand and its undo lasts`(type: Type) = runTest {
        names.enableChapterNameHash.set(false)
        withDatabase(type) { _ ->
            val _ = list(*chapters("old"))
            val id = live("/old/1").id
            download("/old/1", "saved")
            insertCard(false)
            val _ = list(*chapters("new"))
            insertCard(true)

            val waiting = rows().single { it.id == id }
            val item = review.inspect(format, 1, id, checkNotNull(waiting.since))
            review.link(item, item.candidates.single())
            open("/new/1") shouldBe "saved"

            review.undo(review.moves().first().single())
            val _ = list(*chapters("new"))
            (live("/new/1").id != id) shouldBe true
        }
    }

    /**
     * An undone link change leaves the first chapter's file under the second link's name, held for it. Restored, it has
     * to take its own name back, or the chapter now at the second link opens its text.
     */
    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a restored chapter takes its file with it from under another link's name`(type: Type) = runTest {
        names.enableChapterNameHash.set(true)
        withDatabase(type) { _ ->
            val a = Listed("/a", 5.0, name = "Chapter 5")
            val b = a.copy(url = "/b")
            val z = Listed("/z", 6.0, name = "Chapter 6")
            val _ = list(a, z)
            val id = live("/a").id
            download("/a", "original")
            val _ = list(b, z)
            open("/b") shouldBe "original"
            val _ = list(a, b, z)
            review.undo(review.moves().first().single { it.id == id })
            val _ = list(z)

            val kept = rows().single { it.id == id }
            val item = review.inspect(format, 1, id, checkNotNull(kept.since))
            item.downloaded shouldBe true
            review.link(item, kept)
            open("/a") shouldBe "original"
            val _ = list(a, b, z)

            open("/a") shouldBe "original"
            open("/b") shouldBe null
            download("/b", "second")
            open("/b") shouldBe "second"
            open("/a") shouldBe "original"
        }
    }

    /** The save died in the queue, which still held the chapter when its source changed the links. */
    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a cut-off save no longer holds back its chapter once its queued download is gone`(type: Type) = runTest {
        names.enableChapterNameHash.set(false)
        withDatabase(type) { _ ->
            val _ = list(*chapters("old"))
            val ids = chapters("old").map { live(it.url).id }
            cutOff("/old/1")
            queue(ids.first(), isQueued = true)
            val _ = list(*chapters("new"))
            live("/new/1").id shouldNotBe ids.first()

            queue(ids.first(), isQueued = false)
            val _ = list(*chapters("new"))

            chapters("new").map { live(it.url).id } shouldBe ids
            unfinished() shouldBe emptyList()
        }
    }

    /** A downloaded chapter saved again, with the app killed while writing: the finished copy is still there. */
    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a cut-off second save keeps neither the chapter nor its finished copy from a new link`(type: Type) = runTest {
        names.enableChapterNameHash.set(false)
        withDatabase(type) { _ ->
            val _ = list(*chapters("old"))
            val ids = chapters("old").map { live(it.url).id }
            download("/old/1", "finished")
            cutOff("/old/1")

            val _ = list(*chapters("new"))

            chapters("new").map { live(it.url).id } shouldBe ids
            open("/new/1") shouldBe "finished"
        }
    }

    /** The row that held the link meanwhile was read, so it cannot be forgotten to free the name the file needs. */
    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a restore whose name a read chapter reserves is not offered`(type: Type) = runTest {
        names.enableChapterNameHash.set(true)
        withDatabase(type) { _ ->
            val a = Listed("/a", 5.0, name = "Chapter 5")
            val b = a.copy(url = "/b")
            val z = Listed("/z", 6.0, name = "Chapter 6")
            val _ = list(a, z)
            val id = live("/a").id
            download("/a", "original")
            val _ = list(b, z)
            val _ = list(a, b, z)
            review.undo(review.moves().first().single { it.id == id })
            visit(live("/a").id)
            val _ = list(z)
            val before = rows()
            before.count { it.url == "/a" && it.since != null } shouldBe 2

            val kept = before.single { it.id == id }
            val item = review.inspect(format, 1, id, checkNotNull(kept.since))
            item.canRestore shouldBe false
            shouldThrow<IllegalStateException> { review.link(item, kept) }

            rows() shouldBe before
            item.downloaded shouldBe true
        }
    }

    /** As above, for a reader who opens it under Unavailable chapters before the next refresh. */
    @ParameterizedTest
    @EnumSource(Type::class)
    fun `an unavailable chapter can be reviewed once its cut-off download is gone`(type: Type) = runTest {
        names.enableChapterNameHash.set(false)
        withDatabase(type) { _ ->
            val _ = list(*chapters("old"))
            val id = live("/old/1").id
            cutOff("/old/1")
            queue(id, isQueued = true)
            val _ = list(*chapters("new"))
            queue(id, isQueued = false)

            val row = rows().single { it.id == id }
            review.inspect(format, 1, id, checkNotNull(row.since)).targets.isNotEmpty() shouldBe true
            unfinished() shouldBe emptyList()
        }
    }

    /** The app was killed as it saved a chapter. Novels left the chapter waiting for good over the half-written file. */
    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a chapter whose save was cut off still follows its new link`(type: Type) = runTest {
        names.enableChapterNameHash.set(false)
        withDatabase(type) { _ ->
            val _ = list(*chapters("old"))
            val ids = chapters("old").map { live(it.url).id }
            cutOff("/old/1")

            repeat(2) { val _ = list(*chapters("new")) }

            chapters("new").map { live(it.url).id } shouldBe ids
            unfinished() shouldBe emptyList()
        }
    }

    private suspend fun withCopies(type: Type, confirmed: Boolean = false, check: suspend Copies.() -> Unit) {
        names.enableChapterNameHash.set(false)
        withDatabase(type) { driver ->
            val _ = type.sync(db, Listed("/gone", 5.0, name = "Chapter 5"), Listed("/a", 5.0, name = "Chapter 5"))
            if (confirmed) type.markRead(driver, "/gone")
            seed(confirmed)
            check()
        }
    }

    private suspend fun withDatabase(type: Type, check: suspend Copies.(JdbcSqliteDriver) -> Unit) {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        try {
            Database.Schema.create(driver).await()
            driver.execute(null, "PRAGMA foreign_keys = ON", 0).await()
            val db = DatabaseBindings.providesDatabase(driver)
            type.seed(driver)
            Copies(db, type).check(driver)
        } finally {
            driver.close()
        }
    }

    private inner class Copies(val db: Database, private val type: Type) {
        val format = type.contentType
        val ledger = ReleaseLedger(db)
        private val transfers = ReleaseTransfers(ledger)
        private val releases = DownloadReleases(db)
        val guard = ChapterFileGuard(context, releases, manga, novels, sources, storage)
        val mangaQueue = mockk<DownloadManager>(relaxUnitFun = true) {
            coEvery { awaitQueueRestored() } returns Unit
            every { isQueueRestored } returns true
            coEvery { awaitQueueRestored() } returns Unit
            every { getQueuedDownloadOrNull(any()) } returns null
            every { isWriting(any()) } returns false
        }
        val novelQueue = mockk<NovelDownloadManager>(relaxUnitFun = true) {
            coEvery { awaitQueueRestored() } returns Unit
            every { isQueueRestored } returns true
            coEvery { awaitQueueRestored() } returns Unit
            every { queueState } returns MutableStateFlow(emptyList())
        }
        private val settings = RecoveryPreferences(EmittingPreferenceStore())
        private val downloads = RecoveryDownloads(
            context, storage, guard, ledger, transfers, settings,
            { mangaQueue }, { novelQueue }, { mockk(relaxed = true) }, { mockk(relaxed = true) },
        )
        private val options = mockk<RecoveryOptions>(relaxUnitFun = true) {
            every { reviewMoves() } returns false
            every { held(any(), any()) } answers { settings.held(firstArg(), secondArg()) }
            every { hold(any(), any(), any(), any()) } answers {
                settings.hold(firstArg(), secondArg(), thirdArg(), arg(3))
            }
        }
        private val recovery = ChapterRecovery(ledger, transfers, downloads, noHiddenCarry(), options)
        val review = ChapterReview(ledger, transfers, downloads, recovery, FakeRecoveryPurge(), options)

        suspend fun list(vararg chapters: Listed) =
            type.sync(db, *chapters, recovery = { recovery }, recoveryPreferences = settings)

        suspend fun rows() = ledger.rows(format, 1)

        suspend fun visit(id: Long) {
            val at = Instant.fromEpochSeconds(1_000)
            when (type) {
                Type.MANGA -> db.historyQueries.upsert(readAt = at, readDuration = 50, chapterId = id)
                Type.NOVEL -> db.novel_historyQueries.upsert(chapterId = id, readAt = at, timeRead = 50)
            }
            ReadingLogRepositoryImpl(db).record(format.contentType, id, at, 50)
        }

        suspend fun live(url: String) = rows().single { it.since == null && it.url == url }

        /** Under the name a download takes with Add a hash to chapter names off. */
        suspend fun download(url: String, text: String) {
            val row = releases.all(format, listOf(1L)).single { it.url == url }
            File(folder, guard.primary(format, row) + suffix).writeText(text)
        }

        suspend fun queue(id: Long, isQueued: Boolean) {
            when (type) {
                Type.MANGA -> {
                    val job = mockk<Download> { every { status } returns Download.State.QUEUE }
                    every { mangaQueue.getQueuedDownloadOrNull(id) } returns job.takeIf { isQueued }
                }
                Type.NOVEL -> {
                    val job = mockk<NovelDownload> {
                        every { chapterId } returns id
                        every { state } returns NovelDownload.State.QUEUE
                    }
                    every { novelQueue.queueState } returns MutableStateFlow(listOfNotNull(job.takeIf { isQueued }))
                }
            }
        }

        /** What a download of [url] leaves when the app dies part way: manga a folder of pages, a novel one file. */
        suspend fun cutOff(url: String) {
            val row = releases.all(format, listOf(1L)).single { it.url == url }
            val partial = File(folder, guard.primary(format, row) + IN_FLIGHT_SUFFIX)
            when (type) {
                Type.MANGA -> File(partial.apply { mkdirs() }, "001.jpg").writeText("half")
                Type.NOVEL -> partial.writeText("half")
            }
        }

        fun unfinished() = folder.list().orEmpty().filter {
            it.endsWith(IN_FLIGHT_SUFFIX) && !it.startsWith(PARKED_PREFIX)
        }

        private val suffix = when (type) {
            Type.MANGA -> ".cbz"
            Type.NOVEL -> ""
        }
        private val folder = File(root, "src/T").apply { mkdirs() }
        lateinit var legacy: File

        suspend fun repair(screen: Job? = null) {
            val row = ledger.rows(format, 1).single { it.url == "https://reader.test/a" }
            val listing = RemoteListing(
                format,
                1,
                row.source,
                row.titleUrl,
                true,
                listOf(SyncedChapter(row.id, row.url)),
                listOf(ReleaseCandidate("https://READER.test/a", row.name, row.number, row.groups)),
            )
            val plan = recovery.prepare(listing)
            plan.moves.single().id shouldBe row.id
            recovery.commit(listing, plan) {
                // The next read of the download root starts the post-commit file transfer.
                if (screen != null) {
                    every { storage.getDownloadsDirectory() } answers {
                        screen.cancel()
                        directory
                    }
                    every { storage.getNovelDownloadsDirectory() } answers {
                        screen.cancel()
                        directory
                    }
                }
            }
        }

        suspend fun refresh() {
            val _ = type.sync(
                db,
                Listed("/gone", 5.0, name = "Chapter 5"),
                Listed("/a", 5.0, name = "Chapter 5"),
                recovery = { recovery },
            )
        }

        suspend fun seed(confirmed: Boolean) {
            val gone = ledger.rows(format, 1).single { it.url == "/gone" }
            val live = releases.all(format, listOf(1L)).single { it.url == "/a" }
            legacy = File(folder, guard.primary(format, live) + suffix).apply { writeText("retained") }
            // Ordinary duplicates still obey the user's choice to share an unhashed download.
            val normal = guard.inspect(format, checkNotNull(releases.owner(format, 1)), listOf(live))
            normal.destinations.isEmpty() shouldBe true
            normal.readable(live.id) shouldBe true
            val id = ledger.retain(format, gone, at = 100, confirm = confirmed)
            val path = legacy.relativeTo(root).invariantSeparatorsPath
            transfers.protect(id, directory.uri.toString(), path, ChapterFiles(context, directory).proof(path))
            val access = guard.inspect(format, checkNotNull(releases.owner(format, 1)), listOf(live))
            File(folder, access.destinations.getValue(live.id) + suffix).writeText("live")
        }

        suspend fun rewrite(from: String, to: String) {
            val row = ledger.rows(format, 1).single { it.url == from }
            val scan = downloads.scan(format, 1)
            val file = checkNotNull(scan.destination(row, to, checkNotNull(scan.locate(row))))
            val id = ledger.atomic {
                val recovery = ledger.link(format, row, to, null, to, 200, false, false, file)
                transfers.queue(recovery, row.moves + 1, file, undo = false)
                recovery
            }
            downloads.finish(format, 1, id, fresh = true)
        }

        suspend fun downloadAgain(url: String, text: String) {
            val live = releases.all(format, listOf(1L)).single { it.url == url }
            val owner = checkNotNull(releases.owner(format, 1))
            val name = guard.hashed(format, live) + suffix
            val file = File(folder, name)
            file.delete() shouldBe true
            val access = guard.inspect(format, owner, listOf(live))
            access.writable(live.id) shouldBe true
            val destination = access.destinations[live.id] ?: guard.primary(format, live)
            File(folder, destination + suffix).writeText(text)
        }

        suspend fun open(url: String): String? {
            val live = releases.all(format, listOf(1L)).single { it.url == url && it.unavailableAt == null }
            val access = guard.inspect(
                format,
                checkNotNull(releases.owner(format, 1)),
                listOf(live.copy(aliases = emptyList())),
            )
            check(access.readable(live.id))
            val file = access.copies[live.id] ?: when (type) {
                Type.MANGA -> manga.findChapterDir(live.name, live.scanlator, url, "T", site)
                Type.NOVEL -> novels.findChapterFile(
                    Novel.create().copy(id = 1, title = "T", source = "src"),
                    checkNotNull(NovelChapterRepositoryImpl(db).getById(live.id)),
                )
            }
            return file?.openInputStream()?.bufferedReader()?.use { it.readText() }
        }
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
                coEvery { awaitQueueRestored() } returns Unit
                every { getQueuedDownloadOrNull(any()) } returns null
            }
            val novelQueue = mockk<NovelDownloadManager> {
                every { isQueueRestored } returns true
                coEvery { awaitQueueRestored() } returns Unit
                every { queueState } returns MutableStateFlow(emptyList())
            }
            val downloads = RecoveryDownloads(
                context, storage, guard, ledger, transfers, RecoveryPreferences(EmittingPreferenceStore()), {
                    mangaQueue
                }, { novelQueue }, { mangaIndex }, { novelIndex },
            )
            val recovery = ChapterRecovery(ledger, transfers, downloads, noHiddenCarry(), mockk())
            val options = mockk<RecoveryOptions>(relaxUnitFun = true) {
                every { held(any(), any()) } returns emptyList()
            }
            val review = ChapterReview(ledger, transfers, downloads, recovery, FakeRecoveryPurge(), options)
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
