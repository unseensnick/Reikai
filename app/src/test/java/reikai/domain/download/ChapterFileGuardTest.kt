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
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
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
import reikai.domain.chapter.RecoveryDownloads
import reikai.domain.chapter.ReleaseFiles
import reikai.domain.chapter.VerifiedDownload
import reikai.domain.library.StoredType
import reikai.domain.novel.NovelPreferences
import reikai.novel.download.NovelDownloadProvider
import reikai.storage.IN_FLIGHT_SUFFIX
import reikai.util.stubUniFileStatics
import reikai.util.unstubUniFileStatics
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.core.common.preference.InMemoryPreferenceStore.InMemoryPreference
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.source.model.StubSource
import tachiyomi.domain.storage.service.StorageManager
import java.io.File

internal fun openDownloadGuard(): ChapterFileGuard = mockk(relaxed = true) {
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
    private val store = mockk<DownloadReleases> { coEvery { claimPaths(any()) } returns emptyList() }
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
            mockk(), storage, live, mockk(), mockk(), { mockk() }, { mockk() }, { mockk() }, { mockk() },
        )
        val row = activeRow()
        suspend fun located() = downloads.scan(type, owner.id, strict = false).locate(row)
        val path = file.relativeTo(root).invariantSeparatorsPath
        located()?.proof shouldBe ChapterFiles(mockk(), directory).proof(path)
        File(folder, live.primary(type, active) + IN_FLIGHT_SUFFIX).mkdirs()
        shouldThrow<IllegalStateException> { located() }
    }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `a matching name on an empty target must resolve to the original proven file`(type: StoredType) = runTest {
        stubChapterFileUris()
        val target = activeRow()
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
        val moved = owner.copy(title = "Elsewhere")
        val name = guard.primary(type, active)
        val claim = DownloadClaim(retained.id, "root", "123 [Site]/A title/$name", true)
        every { store.watchOwners(type) } returns flowOf(Unit)
        coEvery { store.owner(type, owner.id) } returns owner
        coEvery { store.owners(type, true) } returns listOf(moved)
        coEvery { store.targets(type, owner.id, any()) } returns listOf(active, other)
        coEvery { store.reserved(type, any()) } returns listOf(retained.copy(claims = listOf(claim)))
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
