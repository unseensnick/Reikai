package reikai.domain.download

import android.net.Uri
import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.data.download.DownloadProvider
import eu.kanade.tachiyomi.source.Source
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import reikai.data.chapter.ChapterFiles
import reikai.data.chapter.DownloadClaim
import reikai.data.chapter.DownloadOwner
import reikai.data.chapter.DownloadRelease
import reikai.data.chapter.DownloadReleases
import reikai.data.chapter.ReleaseRow
import reikai.data.chapter.ReleaseTransfers
import reikai.domain.chapter.RecoveryDownloads
import reikai.domain.chapter.RecoveryPreferences
import reikai.domain.chapter.ReleaseFiles
import reikai.domain.chapter.VerifiedDownload
import reikai.domain.library.StoredType
import reikai.domain.novel.NovelPreferences
import reikai.novel.download.NovelDownloadProvider
import reikai.storage.IN_FLIGHT_SUFFIX
import reikai.storage.PARKED_PREFIX
import reikai.util.stubUniFileStatics
import reikai.util.unstubUniFileStatics
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.core.common.preference.InMemoryPreferenceStore.InMemoryPreference
import tachiyomi.data.Chapter_file_claim
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.source.model.StubSource
import tachiyomi.domain.storage.service.StorageManager
import java.io.File

internal fun openDownloadGuard(): ChapterFileGuard = mockk(relaxed = true) {
    coEvery { currentTitle(any(), any()) } answers { secondArg<DownloadOwner>().title }
    coEvery { inspect(any(), any(), any()) } returns DownloadProtection(emptySet(), emptySet())
    every { reservations(any()) } returns flowOf(DownloadReservations())
}

internal fun stubChapterFileUris() {
    val uris = mutableMapOf<String, Uri>()
    every { Uri.fromFile(any()) } answers {
        val actual = firstArg<File>().path
        uris.getOrPut(actual) {
            mockk(relaxed = true) {
                every { scheme } returns "file"
                every { path } returns actual
                every { this@mockk.toString() } returns actual
            }
        }
    }
}

class ChapterFileGuardTest {
    private val owner = DownloadOwner(1, "123", "A title")
    private val active = DownloadRelease(1, 2, "/live", "Chapter 1", null, null)
    private val retained = active.copy(id = 3, url = "/old", unavailableAt = 12L)
    private val other = active.copy(id = 4, url = "/other", name = "Chapter 2")
    private val store = mockk<DownloadReleases> {
        coEvery { claimPaths(any()) } returns emptyList()
        coEvery { separatedPaths(any()) } returns emptyMap()
    }
    private val preferences = LibraryPreferences(InMemoryPreferenceStore())
    private val manga = DownloadProvider(mockk(), mockk(), preferences)
    private val novels =
        NovelDownloadProvider(mockk(), mockk(), manga, preferences, NovelPreferences(InMemoryPreferenceStore()))
    private val storage = mockk<StorageManager>()
    private val guard = ChapterFileGuard(mockk(), store, manga, novels, mockk(), storage)

    @TempDir
    lateinit var root: File

    @BeforeEach
    fun stub() = stubUniFileStatics()

    @AfterEach
    fun unstub() = unstubUniFileStatics()

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `a reader open while its series is renamed can still load a chapter`(type: StoredType) = runTest {
        coEvery { store.owner(type, owner.id) } returns owner
        coEvery { store.owners(type, true) } returns emptyList()
        coEvery { store.targets(type, owner.id, any()) } returns listOf(active)
        val opened = owner.copy(title = "The title before")

        guard.readerAccess(type, opened, active, { it }, { null })?.second?.blocked(active.id) shouldBe false
        guard.readerAccess(type, opened.copy(source = "9"), active, { it }, { null }) shouldBe null
    }

    @Test
    fun `only the verified claimant can open a file after reuse and a move never overwrites a sibling`() = runTest {
        val type = StoredType.NOVELS
        val file = guard.primary(type, retained)
        val relative = "123 [Site]/A title/$file"
        val folder = requireNotNull(UniFile.fromFile(root))
        every { storage.getNovelDownloadsDirectory() } returns folder
        coEvery { store.owner(type, owner.id) } returns owner
        coEvery { store.owners(type, false) } returns listOf(owner)
        val reused = active.copy(url = retained.url)
        val competing = listOf(reused, other)
        val ids = listOf(owner.id)
        coEvery { store.all(type, ids) } returns competing + retained
        guard.listing(type, owner.id)?.size shouldBe 0
        File(root, relative).apply { parentFile!!.mkdirs() }.writeText("old")
        guard.exclusive(type, owner.id, retained.id, file) shouldBe false

        val verified = DownloadClaim(retained.id, folder.uri.toString(), relative, true)
        fun claimed(claim: DownloadClaim) = competing + retained.copy(claims = listOf(claim))
        coEvery { store.all(type, ids) } returns claimed(verified)
        guard.exclusive(type, owner.id, retained.id, file) shouldBe true
        guard.exclusive(type, owner.id, reused.id, file) shouldBe false
        guard.destinationFree(type, owner.id, retained.id, file.uppercase()) shouldBe false
        guard.destinationFree(type, owner.id, retained.id, guard.primary(type, other)) shouldBe false
        guard.destinationFree(type, owner.id, retained.id, "new-address.html") shouldBe true

        coEvery { store.all(type, ids) } returns claimed(verified.copy(verified = false))
        guard.exclusive(type, owner.id, retained.id, file) shouldBe false
        coEvery { store.all(type, ids) } returns claimed(verified.copy(root = "stale"))
        guard.listing(type, owner.id) shouldBe null
        guard.exclusive(type, owner.id, retained.id, file) shouldBe false
        File(root, relative).readText() shouldBe "old"
    }

    @Test
    fun `a title can move past an unavailable chapter only when its download is known absent`() = runTest {
        val type = StoredType.NOVELS
        every { storage.getNovelDownloadsDirectory() } returns UniFile.fromFile(root)
        coEvery { store.owners(type, true) } returns listOf(owner)
        coEvery { store.reserved(type, listOf(owner.id)) } returns listOf(retained)
        val name = guard.primary(type, retained)
        val folder = File(root, "123/A title").apply { mkdirs() }
        File(folder, guard.primary(type, other)).writeText("unrelated")
        guard.blocksTitleMove(type, owner, "New") shouldBe false
        val file = File(folder, name).apply { writeText("kept") }
        guard.blocksTitleMove(type, owner, "New") shouldBe true
        val target = File(root, "123/New/$name").apply { parentFile!!.mkdirs() }
        file.renameTo(target) shouldBe true
        guard.blocksTitleMove(type, owner, "New") shouldBe true
        target.delete() shouldBe true
        every { storage.getNovelDownloadsDirectory() } returns null
        guard.blocksTitleMove(type, owner, "New") shouldBe true
        every { storage.getNovelDownloadsDirectory() } throws SecurityException("Permission denied")
        guard.blocksTitleMove(type, owner, "New") shouldBe true
        val claim = DownloadClaim(retained.id, "previous-root", "123/A title/$name", true)
        coEvery { store.reserved(type, listOf(owner.id)) } returns listOf(retained.copy(claims = listOf(claim)))
        every { storage.getNovelDownloadsDirectory() } returns UniFile.fromFile(root)
        guard.blocksTitleMove(type, owner, "New") shouldBe true
    }

    @Test
    fun `two source folders or an unfinished file cannot prove absence`() = runTest {
        val type = StoredType.NOVELS
        every { storage.getNovelDownloadsDirectory() } returns UniFile.fromFile(root)
        coEvery { store.owner(type, owner.id) } returns owner
        coEvery { store.all(type, listOf(owner.id)) } returns listOf(retained)
        File(root, "123/A title/partial$IN_FLIGHT_SUFFIX").apply { parentFile!!.mkdirs() }.writeText("partial")
        guard.listing(type, owner.id) shouldBe null
        File(root, "123 [Second]").mkdirs()
        guard.listing(type, owner.id) shouldBe null
    }

    @Test
    fun `a reserved scratch name is skipped but an ordinary temporary file still blocks a scan`() = runTest {
        val type = StoredType.NOVELS
        every { storage.getNovelDownloadsDirectory() } returns UniFile.fromFile(root)
        coEvery { store.owner(type, owner.id) } returns owner
        coEvery { store.all(type, listOf(owner.id)) } returns listOf(retained)
        val folder = File(root, "123/A title").apply { mkdirs() }
        File(folder, ".reikai-stage-${"a".repeat(64)}$IN_FLIGHT_SUFFIX").writeText("partial")
        guard.listing(type, owner.id)?.size shouldBe 0
        File(folder, ".reikai-stage-chapter$IN_FLIGHT_SUFFIX").writeText("partial")
        guard.listing(type, owner.id) shouldBe null
    }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `only the manually displaced contender may give up the destination`(type: StoredType) {
        val file = guard.primary(type, active)
        fun index(vararg additional: DownloadRelease): DownloadOwnership {
            val rows = listOf(retained) + additional
            return DownloadOwnership(
                "root",
                rows.associateBy {
                    it.id
                },
                emptyList(),
                rows,
            ) { guard.names(type, it) }
        }
        index(active).destinationFree(retained.id, file) shouldBe false
        index(active).destinationFree(retained.id, file, active.id) shouldBe true
        index(active, active.copy(id = other.id)).destinationFree(retained.id, file, active.id) shouldBe false
        val claim = DownloadClaim(active.id, "root", "source/title/$file", false)
        index(active.copy(claims = listOf(claim))).destinationFree(retained.id, file, active.id) shouldBe false

        val shadow = active.copy(displaced = true, unavailableAt = 10)
        index(shadow).destinationFree(retained.id, file) shouldBe true
        index(shadow.copy(claims = listOf(claim))).destinationFree(retained.id, file) shouldBe false
        index(shadow.copy(displaced = false)).destinationFree(retained.id, file) shouldBe false
    }

    @Test
    fun `a slow storage write only delays readers of the same title folder`() = runTest {
        val slow = async { withChapterFiles(StoredType.MANGA, "Book") { delay(60_000) } }
        runCurrent()
        val same = async { withChapterFiles(StoredType.MANGA, "BOOK") { "same" } }
        val otherTitle = async { withChapterFiles(StoredType.MANGA, "Other") { "other" } }
        runCurrent()
        same.isCompleted shouldBe false
        otherTitle.isCompleted shouldBe true
        slow.await()
        same.await() shouldBe "same"
    }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `a relisted chapter can download without a legacy file and use its hash beside the original`(
        type: StoredType,
    ) = runTest {
        stubChapterFileUris()
        val source = StubSource(123L, "en", "Site")
        val live = ChapterFileGuard(
            mockk(),
            store,
            manga,
            novels,
            mockk { coEvery { getOrStub(source.id) } returns source },
            storage,
        )
        val directory = checkNotNull(UniFile.fromFile(root))
        every { storage.getDownloadsDirectory() } returns directory
        every { storage.getNovelDownloadsDirectory() } returns directory
        coEvery { store.owner(type, owner.id) } returns owner
        coEvery { store.owners(type, true) } returns listOf(owner)
        coEvery { store.targets(type, owner.id, any()) } returns listOf(active)
        coEvery { store.reserved(type, listOf(owner.id)) } returns listOf(retained)
        suspend fun access() = live.inspect(type, owner, listOf(active))
        access().blocked(active.id) shouldBe false

        val (site, hashed) = when (type) {
            StoredType.MANGA -> manga.getSourceDirName(source) to
                manga.getChapterDirName(active.name, null, active.url, enableChapterNameHash = true)
            StoredType.NOVELS -> owner.source to novels.chapterFileName(active.name, active.url, true)
        }
        val folder = File(root, "$site/${owner.title}").apply { mkdirs() }
        val legacy = File(folder, live.primary(type, active)).apply { writeText("retained") }
        access().blocked(active.id) shouldBe true
        access().destinations[active.id] shouldBe hashed
        File(folder, hashed).writeText("new")
        access().blocked(active.id) shouldBe false
        access().copies[active.id]?.name shouldBe hashed
        legacy.readText() shouldBe "retained"
    }

    @Test
    fun `an unrelated claim on this title cannot bypass another title's reserved name`() = runTest {
        val type = StoredType.NOVELS
        val foreign = owner.copy(id = 20)
        every { storage.getNovelDownloadsDirectory() } returns UniFile.fromFile(root)
        coEvery { store.owner(type, owner.id) } returns owner
        coEvery { store.owners(type, true) } returns listOf(owner, foreign)
        coEvery { store.targets(type, owner.id, any()) } returns listOf(active)
        coEvery { store.reserved(type, any()) } returns listOf(
            retained.copy(owner = foreign.id),
            other.copy(unavailableAt = 1L),
        )

        guard.inspect(type, owner, listOf(active)).writable(active.id) shouldBe false
    }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `renaming a hash moves only its own copy and refuses an occupied destination`(type: StoredType) {
        val suffix = when (type) {
            StoredType.MANGA -> ".cbz"
            StoredType.NOVELS -> ""
        }
        val legacy = File(root, "Chapter$suffix").apply { writeText("retained") }
        val live = File(root, "Chapter_123abc$suffix").apply { writeText("current") }
        val target = File(root, "New_123abc$suffix").apply { writeText("another") }
        val listed = checkNotNull(UniFile.fromFile(root)).listFiles()!!.single { it.name == live.name }
        val previous = DownloadProtection(
            emptySet(),
            emptySet(),
            setOf(active.id),
            copies = mapOf(active.id to listed),
        )
        val next = DownloadProtection(
            emptySet(),
            setOf(active.id),
            setOf(active.id),
            destinations = mapOf(active.id to "New_123abc"),
        )
        fun relocate() = next.renameShared(mockk(), active.id, previous, UniFile.fromFile(legacy), "New")

        relocate() shouldBe false
        target.readText() shouldBe "another"
        target.delete() shouldBe true
        relocate() shouldBe true
        legacy.readText() shouldBe "retained"
        target.readText() shouldBe "current"
    }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `a reused address cannot serve a retained copy but a distinct live file still opens`(
        type: StoredType,
    ) = runTest {
        stubChapterFileUris()
        val source = StubSource(123L, "en", "Site")
        val files = ChapterFileGuard(
            mockk(),
            store,
            manga,
            novels,
            mockk { coEvery { getOrStub(source.id) } returns source },
            storage,
        )
        val directory = checkNotNull(UniFile.fromFile(root))
        val site = when (type) {
            StoredType.MANGA -> manga.getSourceDirName(source)
            StoredType.NOVELS -> owner.source
        }
        val path = "$site/${owner.title}/${files.primary(type, retained)}"
        File(root, path).apply { parentFile!!.mkdirs() }.writeText("original")
        val disk = ChapterFiles(mockk(), directory)
        val proof = disk.proof(path)
        val rootId = directory.uri.toString()
        val held = retained.copy(claims = listOf(DownloadClaim(retained.id, rootId, path, true)))
        val reused = active.copy(url = retained.url)
        val live = reused.copy(name = "Independent chapter")
        every { storage.getDownloadsDirectory() } returns directory
        every { storage.getNovelDownloadsDirectory() } returns directory
        coEvery { store.owner(type, owner.id) } returns owner
        coEvery { store.owners(type, any()) } returns listOf(owner)
        coEvery { store.reserved(type, any()) } returns listOf(held)
        coEvery { store.all(type, any()) } returns listOf(held, reused)
        coEvery { store.targets(type, owner.id, any()) } returns listOf(reused)
        val access = files.inspect(type, owner, listOf(reused))
        access.readable(reused.id) shouldBe false
        access.writable(reused.id) shouldBe false
        val transfers = mockk<ReleaseTransfers> {
            coEvery { claims(1L) } returns
                listOf(Chapter_file_claim(1L, rootId, ChapterFiles.pathKey(path), path, proof, 1L))
        }
        val downloads = RecoveryDownloads(
            mockk(), storage, files, mockk(), transfers,
            RecoveryPreferences(InMemoryPreferenceStore()), { mockk() }, { mockk() }, { mockk() }, { mockk() },
        )
        val row = activeRow().copy(id = held.id, url = held.url, since = held.unavailableAt, recovery = 1L)
        downloads.scan(type, owner.id).locate(row) shouldBe VerifiedDownload(rootId, path, proof)

        val separate = File(root, "$site/${owner.title}/${files.primary(type, live)}")
        separate.writeText("new")
        coEvery { store.targets(type, owner.id, any()) } returns listOf(live)
        files.readableDownloads(type, owner, listOf(live)) shouldBe setOf(live.id)
        disk.read(path, proof).decodeToString() shouldBe "original"
    }

    @Test
    fun `a claim on another root does not prevent locating an unrelated release`() = runTest {
        stubChapterFileUris()
        val type = StoredType.NOVELS
        val directory = checkNotNull(UniFile.fromFile(root))
        every { storage.getNovelDownloadsDirectory() } returns directory
        coEvery { store.owner(type, owner.id) } returns owner
        coEvery { store.owners(type, false) } returns listOf(owner)
        val claim = DownloadClaim(retained.id, "old root", "123/A title/old.html", true)
        val held = retained.copy(name = "Other", claims = listOf(claim))
        coEvery { store.all(type, listOf(owner.id)) } returns listOf(active, held)
        val downloads = RecoveryDownloads(
            mockk(), storage, guard, mockk(), mockk(),
            RecoveryPreferences(InMemoryPreferenceStore()), { mockk() }, { mockk() }, { mockk() }, { mockk() },
        )
        val scan = downloads.scan(type, owner.id)
        scan.locate(activeRow()) shouldBe null
        val old = activeRow().copy(id = held.id, url = held.url, since = held.unavailableAt)
        shouldThrow<IllegalStateException> { scan.locate(old) }
    }

    private fun activeRow() = ReleaseRow(
        id = active.id, owner = owner.id, source = owner.source, titleUrl = "/book", title = owner.title,
        url = active.url, name = active.name, number = 1.0, groups = emptyList(), since = null, read = false,
        bookmark = false, progress = 0, key = null, recovery = null, confirmed = null,
        correction = null, marked = null, group = null, visits = 0, sessions = 0,
        decisions = 0, translated = 0, extra = 0, moves = 0, pending = 0,
    )

    @Test
    fun `a partial manga sibling permits proof of a finished download but a matching partial blocks it`() = runTest {
        stubChapterFileUris()
        val source = StubSource(123L, "en", "Site")
        val type = StoredType.MANGA
        val live = ChapterFileGuard(
            mockk(),
            store,
            manga,
            novels,
            mockk { coEvery { getOrStub(source.id) } returns source },
            storage,
        )
        val directory = checkNotNull(UniFile.fromFile(root))
        every { storage.getDownloadsDirectory() } returns directory
        coEvery { store.owner(type, owner.id) } returns owner
        coEvery { store.owners(type, false) } returns listOf(owner)
        coEvery { store.all(type, listOf(owner.id)) } returns listOf(active, other)
        val folder = File(root, "${manga.getSourceDirName(source)}/${owner.title}").apply { mkdirs() }
        val file = File(folder, live.primary(type, active) + ".cbz").apply { writeText("original") }
        File(folder, live.primary(type, other) + IN_FLIGHT_SUFFIX).mkdirs()
        val downloads = RecoveryDownloads(
            mockk(), storage, live, mockk(), mockk(), RecoveryPreferences(InMemoryPreferenceStore()),
            {
                mockk {
                    every { isQueueRestored } returns true
                    every { isWriting(any()) } returns false
                    every { getQueuedDownloadOrNull(any()) } returns null
                }
            },
            { mockk() }, { mockk() }, { mockk() },
        )
        val row = activeRow()
        suspend fun located(leaving: Boolean = false) =
            downloads.scan(type, owner.id).locate(row, leaving = leaving)
        val path = file.relativeTo(root).invariantSeparatorsPath
        located()?.proof shouldBe ChapterFiles(mockk(), directory).proof(path)
        val partial = File(folder, live.primary(type, active) + IN_FLIGHT_SUFFIX).apply { mkdirs() }
        File(partial, "001.jpg").writeText("page")
        shouldThrow<IllegalStateException> { located() }
        // Once the source drops a chapter whose only download failed, that is set aside, not deleted.
        file.delete() shouldBe true
        located(leaving = true) shouldBe null
        partial.exists() shouldBe false
        folder.listFiles()!!.count { File(it, "001.jpg").exists() } shouldBe 1
    }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `a target with progress must still resolve a matching name to the proven file`(type: StoredType) = runTest {
        stubChapterFileUris()
        val target = activeRow().copy(progress = 1L)
        val rootFile = File(root, type.name).apply { mkdirs() }
        val directory = requireNotNull(UniFile.fromFile(rootFile))
        every { storage.getDownloadsDirectory() } returns directory
        every { storage.getNovelDownloadsDirectory() } returns directory
        coEvery { store.owner(type, owner.id) } returns owner
        coEvery { store.owners(type, false) } returns listOf(owner)
        val name = guard.primary(type, active)
        val path = "123/A title/$name"
        val actual = File(rootFile, path).apply { parentFile!!.mkdirs() }
        actual.writeText("original")
        val files = ChapterFiles(mockk(), directory)
        val original = VerifiedDownload(directory.uri.toString(), path, files.proof(path))
        val claim = DownloadClaim(retained.id, original.root, path, true)
        val title = directory.listFiles()!!.single().listFiles()!!.single()
        fun snapshot(verified: Boolean): ReleaseFiles {
            val source = retained.copy(claims = listOf(claim.copy(verified = verified)))
            return ReleaseFiles(
                mockk(),
                directory,
                type,
                guard,
                mapOf(source.id to source, active.id to active),
                title.listFiles()!!.associateBy { checkNotNull(it.name) },
                mockk(),
            )
        }
        val scan = snapshot(true)
        scan.ensureEmpty(target, original)
        shouldThrow<IllegalStateException> { scan.ensureEmpty(target, null) }
        shouldThrow<IllegalStateException> { snapshot(false).ensureEmpty(target, original) }
        actual.writeText("distinct")
        shouldThrow<IllegalStateException> { scan.ensureEmpty(target, original) }
        actual.readText() shouldBe "distinct"
    }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `old queue entries do not authorize changed or missing chapters even without claims`(
        type: StoredType,
    ) = runTest {
        coEvery { store.owner(type, owner.id) } returns owner
        coEvery { store.targets(type, owner.id, any()) } returns listOf(active, retained)
        coEvery { store.owners(type, true) } returns emptyList()
        val access = guard.inspect(
            type,
            owner,
            listOf(active.copy(url = "/moved"), retained.copy(unavailableAt = null), other),
        )
        access.stale shouldBe setOf(active.id, retained.id, other.id)
        guard.inspect(type, owner.copy(title = "Old title"), listOf(active)).stale shouldBe setOf(active.id)
    }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `distinct hashes need a trusted listing without a shared legacy file`(type: StoredType) = runTest {
        val prefs = LibraryPreferences(
            InMemoryPreferenceStore(sequenceOf(InMemoryPreference("pref_enable_chapter_name_hash", true, false))),
        )
        val source = mockk<Source> {
            every { id } returns 123L
            every { name } returns "Site"
            every { lang } returns "en"
        }
        val hashedManga = DownloadProvider(mockk(), storage, prefs)
        val hashedNovels = NovelDownloadProvider(
            mockk(),
            storage,
            hashedManga,
            prefs,
            NovelPreferences(InMemoryPreferenceStore()),
        )
        val hashed = ChapterFileGuard(
            mockk(),
            store,
            hashedManga,
            hashedNovels,
            mockk { coEvery { getOrStub(123L) } returns source },
            storage,
        )
        val live = active.copy(scanlator = "Group")
        val gone = retained.copy(scanlator = "Group")
        val sourceName = if (type == StoredType.MANGA) hashedManga.getSourceDirName(source) else owner.source
        val directory = File(root, type.name).apply { mkdirs() }
        every { storage.getDownloadsDirectory() } returns UniFile.fromFile(directory)
        every { storage.getNovelDownloadsDirectory() } returns UniFile.fromFile(directory)
        coEvery { store.owner(type, owner.id) } returns owner
        coEvery { store.targets(type, owner.id, any()) } returns listOf(live)
        coEvery { store.owners(type, true) } returns listOf(owner)
        coEvery { store.reserved(type, listOf(owner.id)) } returns listOf(gone)
        suspend fun blocked() = hashed.inspect(type, owner, listOf(live)).blocked(live.id)
        blocked() shouldBe false

        val folder = File(directory, "$sourceName/${owner.title}").apply { mkdirs() }
        val primary = hashed.primary(type, live)
        File(folder, primary + IN_FLIGHT_SUFFIX).writeText("in progress")
        File(folder, hashed.primary(type, gone)).writeText("retained")
        blocked() shouldBe false
        coEvery { store.reserved(type, listOf(owner.id)) } returns listOf(gone.copy(aliases = listOf(live.url)))
        blocked() shouldBe true
        coEvery { store.reserved(type, listOf(owner.id)) } returns listOf(gone)

        val legacy = guard.primary(type, live)
        val shared = File(folder, legacy)
        shared.writeText("unknown owner")
        blocked() shouldBe true
        shared.renameTo(File(folder, "$legacy.old")) shouldBe true
        blocked() shouldBe true

        every { storage.getDownloadsDirectory() } returns null
        every { storage.getNovelDownloadsDirectory() } returns null
        blocked() shouldBe true
    }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `only matching legacy names in the same folder are reserved`(type: StoredType) = runTest {
        val sibling = owner.copy(id = 20, title = "A TITLE")
        coEvery { store.owner(type, owner.id) } returns owner
        coEvery { store.targets(type, owner.id, any()) } returns listOf(active, other)
        coEvery { store.owners(type, true) } returns listOf(sibling, owner.copy(id = 30, title = "Elsewhere"))
        coEvery { store.reserved(type, listOf(20L)) } returns listOf(retained.copy(owner = 20, name = "CHAPTER 1"))
        guard.inspect(type, owner, listOf(active, other)) shouldBe DownloadProtection(emptySet(), setOf(active.id))
    }

    @Test
    fun `page saves do not regenerate filenames but an alias change reserves its own name`() = runTest {
        val type = StoredType.NOVELS
        val provider = mockk<NovelDownloadProvider> {
            every { sourceFolderKey(any()) } returns owner.source
            every { validChapterFileNames(any<String>(), any()) } answers { listOf(secondArg<String>()) }
        }
        val files = ChapterFileGuard(mockk(), store, manga, provider, mockk(), storage)
        every { store.watchOwners(type) } returns flow {
            emit(Unit)
            delay(200)
            emit(Unit)
            delay(200)
            emit(Unit)
        }
        coEvery { store.owners(type, true) } returns listOf(owner)
        coEvery { store.reserved(type, any()) } returnsMany listOf(
            listOf(retained),
            listOf(retained.copy()),
            listOf(retained.copy(aliases = listOf("/former"))),
        )
        files.reservations(type).toList().map { it.forTitle(owner.source, owner.title) } shouldBe
            listOf(setOf("/old"), setOf("/old", "/former"))
        verify(exactly = 2) { provider.validChapterFileNames(retained.name, retained.url) }
    }

    @Test
    fun `the index and queue exclude the same retained filename after a title rename`() = runTest {
        val type = StoredType.NOVELS
        val moved = owner.copy(id = 99, title = "Elsewhere")
        val name = guard.primary(type, active)
        val claim = DownloadClaim(retained.id, "root", "123 [Site]/A title/$name", true)
        every { store.watchOwners(type) } returns flowOf(Unit)
        coEvery { store.owner(type, owner.id) } returns owner
        coEvery { store.owners(type, true) } returns listOf(moved)
        coEvery { store.targets(type, owner.id, any()) } returns listOf(active, other)
        coEvery { store.claimPaths(type) } returns listOf(moved.id to claim.path)
        coEvery { store.reserved(type, any()) } returns listOf(retained.copy(owner = moved.id, claims = listOf(claim)))
        val index = guard.reservations(type).first()
        val reserved = index.forTitle(owner.source, owner.title)
        DownloadReservations.matches(listOf(name), setOf(name), reserved) shouldBe false
        guard.readableDownloads(type, owner, listOf(active, other)) shouldBe setOf(other.id)
    }

    @Test
    fun `renaming a title does not release a claim in its former folder`() = runTest {
        val type = StoredType.NOVELS
        val renamed = owner.copy(id = 40, title = "Elsewhere")
        val path = "123 [Name]/A title/" + guard.primary(type, active)
        coEvery { store.owners(type, true) } returns listOf(renamed)
        coEvery { store.claimPaths(type) } returns listOf(40L to path)
        guard.protectedFolder(type, owner) shouldBe true
        guard.protectedFolder(type, owner.copy(title = "Other")) shouldBe false
    }

    /** A group or a title can end like a link's hash, and its name is still one two chapters can share. */
    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `a name kept free for an undo is refused to all but the chapter whose link it carries`(type: StoredType) =
        runTest {
            preferences.enableChapterNameHash.set(false)
            val suffix = if (type == StoredType.MANGA) ".cbz" else ""
            val dated = active.copy(name = "Team_240115")
            val path = "source/title/" + guard.primary(type, dated) + suffix
            coEvery { store.owner(type, owner.id) } returns owner
            coEvery { store.owners(type, true) } returns emptyList()
            coEvery { store.targets(type, owner.id, any()) } returns listOf(dated)
            coEvery { store.all(type, any()) } returns listOf(dated)
            coEvery { store.reserved(type, any()) } returns emptyList()
            coEvery { store.separatedPaths(type) } returns mapOf(owner.id to listOf(path))
            every { storage.getDownloadsDirectory() } returns null
            every { storage.getNovelDownloadsDirectory() } returns null
            guard.inspect(type, owner, listOf(dated)).blocked(dated.id) shouldBe true

            val own = "source/title/" + guard.hashed(type, dated) + suffix
            coEvery { store.separatedPaths(type) } returns mapOf(owner.id to listOf(own))
            guard.inspect(type, owner, listOf(dated)).blocked(dated.id) shouldBe false
        }

    /** What deleting a series takes of its folder while an unavailable chapter keeps a download there. */
    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `deleting a series spares every name a kept chapter may have`(type: StoredType) = runTest {
        val html = if (type == StoredType.NOVELS) ".html" else ""
        val claim = DownloadClaim(retained.id, "root", "source/A title/Under an old name$html", true)
        coEvery { store.owners(type, true) } returns listOf(owner)
        coEvery { store.reserved(type, listOf(owner.id)) } returns listOf(
            retained.copy(claims = listOf(claim)),
            retained.copy(id = 9, name = "Days of.old"),
        )
        coEvery { store.separatedPaths(type) } returns mapOf(owner.id to listOf("source/A title/Separated$html"))
        val own = guard.primary(type, retained)
        val kept = listOf(
            own,
            "$own$IN_FLIGHT_SUFFIX",
            "Under an old name$html",
            "Separated$html",
            "Days of.old$html",
            ".nomedia",
            "${PARKED_PREFIX}reikai-9",
        )
        val spare = listOf("Chapter 9$html", "Chapter 9$html$IN_FLIGHT_SUFFIX")
        val files = (kept + spare).map { UniFile.fromFile(File(root, it).apply { writeText("x") })!! }

        guard.unclaimed(type, owner, files).map { it.name } shouldBe spare

        // A series renamed since still has its chapters here, and only one of them is claimed
        coEvery { store.owners(type, true) } returns listOf(owner, owner.copy(id = 40))
        coEvery { store.reserved(type, any()) } returns listOf(retained)
        guard.unclaimed(type, owner, files) shouldBe emptyList()
    }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `a pending claim protects the file until release`(type: StoredType) = runTest {
        val fileName = guard.primary(type, active) + if (type == StoredType.MANGA) ".cbz" else ""
        val claim = DownloadClaim(retained.id, "root", "source/title/$fileName", false)
        coEvery { store.owner(type, owner.id) } returns owner
        coEvery { store.targets(type, owner.id, any()) } returns listOf(active)
        coEvery { store.owners(type, true) } returns listOf(owner)
        coEvery { store.reserved(type, listOf(owner.id)) } returns listOf(
            retained.copy(name = "Different", claims = listOf(claim)),
        )
        guard.inspect(type, owner, listOf(active)).occupied shouldBe setOf(active.id)
        coEvery { store.reserved(type, listOf(owner.id)) } returns emptyList()
        guard.inspect(type, owner, listOf(active)).blocked(active.id) shouldBe false
    }
}
