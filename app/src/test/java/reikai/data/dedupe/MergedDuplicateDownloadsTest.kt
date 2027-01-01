package reikai.data.dedupe

import android.content.Context
import android.content.SharedPreferences
import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.data.download.DownloadCache
import eu.kanade.tachiyomi.data.download.DownloadProvider
import eu.kanade.tachiyomi.data.download.DownloadStore
import eu.kanade.tachiyomi.util.storage.DiskUtil
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeSameInstanceAs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import reikai.data.dedupe.DownloadFolderMerge.COPY_SUFFIX
import reikai.domain.dedupe.MergedDuplicate
import reikai.domain.dedupe.MergedDuplicateChapter
import reikai.domain.download.QueuedChapter
import reikai.domain.library.ContentType
import reikai.domain.novel.NovelChapterRepository
import reikai.domain.novel.NovelPreferences
import reikai.domain.novel.NovelRepository
import reikai.domain.novel.model.Novel
import reikai.domain.source.SourceTitlesRepository
import reikai.novel.download.FakeSharedPreferences
import reikai.novel.download.NovelDownloadCache
import reikai.novel.download.NovelDownloadProvider
import reikai.novel.download.NovelDownloadStore
import reikai.util.stubUniFileStatics
import reikai.util.unstubUniFileStatics
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.domain.chapter.interactor.GetChapter
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.manga.interactor.GetManga
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.source.model.StubSource
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.domain.storage.service.StorageManager
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream

/**
 * What a merged-away copy left outside the database under its title (a download folder) or its ids (a queued
 * download), carried to the survivor for both types by one path. Storage is a fake tree whose rename behaves
 * as Android's document provider does: it never overwrites, it picks a free name instead.
 */
class MergedDuplicateDownloadsTest {

    private val libraryPreferences = LibraryPreferences(InMemoryPreferenceStore())

    private var writes = Writes.OK

    /** Storage as Android's shared storage is: a lookup finds a name in any letter case, and a rename avoids one. */
    private var caseBlind = false

    private val mangaRoot = FakeDir("downloads", parent = null)
    private val novelRoot = FakeDir("novel_downloads", parent = null)

    private val storageManager = mockk<StorageManager> {
        every { getDownloadsDirectory() } returns mangaRoot.file
        every { getNovelDownloadsDirectory() } returns novelRoot.file
        every { changes } returns MutableSharedFlow()
    }
    private val downloadProvider = DownloadProvider(mockk(), storageManager, libraryPreferences)
    private val novelProvider =
        NovelDownloadProvider(
            mockk(),
            storageManager,
            downloadProvider,
            libraryPreferences,
            NovelPreferences(InMemoryPreferenceStore()),
        )

    private val sourceManager = mockk<SourceManager> {
        coEvery { getOrStub(SOURCE_ID) } returns StubSource(id = SOURCE_ID, lang = "en", name = "Src")
        coEvery { getAll() } returns emptyList()
        coEvery { getStubSources() } returns listOf(
            StubSource(id = TWIN_ID, lang = "en", name = "Src"),
            StubSource(id = TWIN_ID + 1, lang = "en", name = "Elsewhere"),
        )
    }
    private val getManga = mockk<GetManga> {
        coEvery { await(SURVIVOR) } returns Manga.create().copy(id = SURVIVOR, source = SOURCE_ID, title = KEPT)
    }
    private val novelRepository = mockk<NovelRepository> {
        coEvery { getById(SURVIVOR) } returns Novel.create().copy(id = SURVIVOR, source = NOVEL_SOURCE, title = KEPT)
    }

    private val existingChapters = mutableSetOf<Long>()
    private val getChapter = mockk<GetChapter> {
        coEvery { await(any<Long>()) } answers { if (firstArg<Long>() in existingChapters) mockk() else null }
    }
    private val novelChapterRepository = mockk<NovelChapterRepository> {
        coEvery { getById(any()) } answers { if (firstArg<Long>() in existingChapters) mockk() else null }
    }

    private val preferences = mutableMapOf<String, SharedPreferences>()
    private val context = mockk<Context> {
        every { getSharedPreferences(any(), any()) } answers
            { preferences.getOrPut(firstArg()) { FakeSharedPreferences() } }
    }
    private val downloadStore = DownloadStore(context, sourceManager, Json, getManga, getChapter)
    private val novelStore = NovelDownloadStore(context, novelChapterRepository)

    private val downloadCache = mockk<DownloadCache>(relaxed = true)
    private val novelCache = mockk<NovelDownloadCache>(relaxed = true)

    private val downloads = MergedDuplicateDownloads(
        context = context,
        downloadProvider = downloadProvider,
        downloadCache = downloadCache,
        downloadStore = downloadStore,
        sourceManager = sourceManager,
        getManga = getManga,
        getChapter = getChapter,
        novelProvider = novelProvider,
        novelCache = novelCache,
        novelRepository = novelRepository,
        novelChapterRepository = novelChapterRepository,
        sourceTitles = object : SourceTitlesRepository {
            override suspend fun otherMangaTitles(sourceIds: Collection<Long>, mangaId: Long): List<String> {
                // A source of the same name and language has its downloads in the same folder
                sourceIds.toSet() shouldBe setOf(SOURCE_ID, TWIN_ID)
                return otherTitles
            }
            override suspend fun otherNovelTitles(sources: Collection<String>, novelId: Long) = otherTitles
        },
    )

    /** The other series on the survivor's source. */
    private var otherTitles = emptyList<String>()

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a merged-away copy's downloads move to the survivor's title when it has none of its own`(type: Type) =
        runTest {
            val chapter = sourceDir(type).dir(OLD).dir("Chapter 1")

            val _ = downloads.carryFolders(listOf(duplicate(type, OLD)))

            sourceDir(type).child(KEPT)?.findFile("Chapter 1") shouldBeSameInstanceAs chapter.file
        }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a copy titled apart only in letter case takes the survivor's title on a case-blind disk`(type: Type) =
        runTest {
            caseBlind = true
            val _ = sourceDir(type).dir(KEPT.uppercase()).dir("Chapter 1")

            val _ = downloads.carryFolders(listOf(duplicate(type, KEPT.uppercase())))

            sourceDir(type).names() shouldBe listOf(KEPT)
        }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a copy titled apart only in letter case merges into the survivor's own folder where both exist`(type: Type) =
        runTest {
            val _ = type.chapter(sourceDir(type).dir(KEPT), CH1, "kept")
            val _ = type.chapter(sourceDir(type).dir(KEPT.uppercase()), CH2, "old")

            val _ = downloads.carryFolders(listOf(duplicate(type, KEPT.uppercase())))

            type.read(sourceDir(type).dir(KEPT), CH2) shouldBe "old"
        }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `copies that shared a title leave their one folder as it was`(type: Type) = runTest {
        val _ = sourceDir(type).dir(KEPT).dir("Chapter 1")

        val _ = downloads.carryFolders(listOf(duplicate(type, KEPT)))

        sourceDir(type).names() shouldBe listOf(KEPT)
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `the survivor's own downloads are kept when a merged-away copy has a folder too`(type: Type) = runTest {
        val kept = sourceDir(type).dir(KEPT).dir("Chapter 1")
        val _ = sourceDir(type).dir(OLD).dir("Chapter 1")

        val _ = downloads.carryFolders(listOf(duplicate(type, OLD)))

        sourceDir(type).child(KEPT)?.findFile("Chapter 1") shouldBeSameInstanceAs kept.file
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a chapter only the merged-away copy has moves into the survivor's folder`(type: Type) = runTest {
        val _ = type.chapter(sourceDir(type).dir(KEPT), CH1, "kept")
        val _ = type.chapter(sourceDir(type).dir(OLD), CH2, "old")

        val _ = downloads.carryFolders(listOf(duplicate(type, OLD)))

        type.read(sourceDir(type).dir(KEPT), CH2) shouldBe "old"
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a folder a series added since has the title of is not the copy's to move`(type: Type) = runTest {
        otherTitles = listOf(OLD.uppercase())
        val _ = type.chapter(sourceDir(type).dir(OLD), CH1, "theirs")

        downloads.carryFolders(listOf(duplicate(type, OLD))) shouldBe true

        sourceDir(type).names() shouldBe listOf(OLD)
        type.read(sourceDir(type).dir(OLD), CH1) shouldBe "theirs"
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a chapter both copies have keeps the survivor's download`(type: Type) = runTest {
        val _ = type.chapter(sourceDir(type).dir(KEPT), CH1, "kept")
        val _ = type.chapter(sourceDir(type).dir(OLD), CH1, "old")

        val _ = downloads.carryFolders(listOf(duplicate(type, OLD)))

        type.read(sourceDir(type).dir(KEPT), CH1) shouldBe "kept"
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a chapter both copies have stays in the merged-away folder`(type: Type) = runTest {
        val _ = type.chapter(sourceDir(type).dir(KEPT), CH1, "kept")
        val _ = type.chapter(sourceDir(type).dir(OLD), CH1, "old")

        val _ = downloads.carryFolders(listOf(duplicate(type, OLD)))

        type.read(sourceDir(type).dir(OLD), CH1) shouldBe "old"
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a merged-away folder the merge emptied is set aside under a hidden name`(type: Type) = runTest {
        val _ = type.chapter(sourceDir(type).dir(KEPT), CH1, "kept")
        val _ = type.chapter(sourceDir(type).dir(OLD), CH2, "old")

        val _ = downloads.carryFolders(listOf(duplicate(type, OLD)))

        sourceDir(type).names().sorted() shouldBe listOf(".moved-$OLD", KEPT)
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a merged-away folder with a chapter left in it is kept`(type: Type) = runTest {
        val _ = type.chapter(sourceDir(type).dir(KEPT), CH1, "kept")
        val _ = type.chapter(sourceDir(type).dir(OLD), CH1, "old")
        val _ = type.chapter(sourceDir(type).dir(OLD), CH2, "old")

        val _ = downloads.carryFolders(listOf(duplicate(type, OLD)))

        sourceDir(type).names() shouldContainExactlyInAnyOrder listOf(KEPT, OLD)
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a copy that fails part way leaves the merged-away chapter in place`(type: Type) = runTest {
        val _ = type.chapter(sourceDir(type).dir(KEPT), CH1, "kept")
        val _ = type.chapter(sourceDir(type).dir(OLD), CH2, "old")
        writes = Writes.FAIL

        val _ = downloads.carryFolders(listOf(duplicate(type, OLD)))

        type.read(sourceDir(type).dir(OLD), CH2) shouldBe "old"
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a copy that came out short leaves the merged-away chapter in place`(type: Type) = runTest {
        val _ = type.chapter(sourceDir(type).dir(KEPT), CH1, "kept")
        val _ = type.chapter(sourceDir(type).dir(OLD), CH2, "old")
        writes = Writes.SHORT

        val _ = downloads.carryFolders(listOf(duplicate(type, OLD)))

        type.read(sourceDir(type).dir(OLD), CH2) shouldBe "old"
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a copy that came out short is not left in the survivor's folder`(type: Type) = runTest {
        val _ = type.chapter(sourceDir(type).dir(KEPT), CH1, "kept")
        val _ = type.chapter(sourceDir(type).dir(OLD), CH2, "old")
        writes = Writes.SHORT

        val _ = downloads.carryFolders(listOf(duplicate(type, OLD)))

        sourceDir(type).dir(KEPT).names() shouldBe listOf(type.entryName(CH1))
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a run after a failed copy finishes the merge`(type: Type) = runTest {
        val _ = type.chapter(sourceDir(type).dir(KEPT), CH1, "kept")
        val _ = type.chapter(sourceDir(type).dir(OLD), CH2, "old")
        writes = Writes.FAIL
        val _ = downloads.carryFolders(listOf(duplicate(type, OLD)))
        writes = Writes.OK

        val _ = downloads.carryFolders(listOf(duplicate(type, OLD)))

        type.read(sourceDir(type).dir(KEPT), CH2) shouldBe "old"
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a half-made copy an interrupted run left is replaced by a whole one`(type: Type) = runTest {
        val kept = sourceDir(type).dir(KEPT)
        val _ = type.chapter(kept, CH1, "kept")
        val _ = type.leftover(kept, CH2, "o")
        val _ = type.chapter(sourceDir(type).dir(OLD), CH2, "old")

        val _ = downloads.carryFolders(listOf(duplicate(type, OLD)))

        kept.names() shouldContainExactlyInAnyOrder listOf(type.entryName(CH1), type.entryName(CH2))
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a half-made copy is cleared away even when the survivor has the chapter by now`(type: Type) = runTest {
        val kept = sourceDir(type).dir(KEPT)
        val _ = type.chapter(kept, CH2, "kept")
        val _ = type.leftover(kept, CH2, "o")
        val _ = type.chapter(sourceDir(type).dir(OLD), CH2, "old")

        val _ = downloads.carryFolders(listOf(duplicate(type, OLD)))

        kept.names() shouldBe listOf(type.entryName(CH2))
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a merged-away folder is left whole when the volume has no room for it`(type: Type) = runTest {
        val _ = type.chapter(sourceDir(type).dir(KEPT), CH1, "kept")
        val _ = type.chapter(sourceDir(type).dir(OLD), CH2, "old")
        freeSpace(0L)

        val _ = downloads.carryFolders(listOf(duplicate(type, OLD)))

        type.read(sourceDir(type).dir(OLD), CH2) shouldBe "old"
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `the carry reports a folder merge it could not finish`(type: Type) = runTest {
        val _ = type.chapter(sourceDir(type).dir(KEPT), CH1, "kept")
        val _ = type.chapter(sourceDir(type).dir(OLD), CH2, "old")
        writes = Writes.FAIL

        downloads.carryFolders(listOf(duplicate(type, OLD))) shouldBe false
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a chapter left in place because the survivor has it counts as finished`(type: Type) = runTest {
        val _ = type.chapter(sourceDir(type).dir(KEPT), CH1, "kept")
        val _ = type.chapter(sourceDir(type).dir(OLD), CH1, "old")

        downloads.carryFolders(listOf(duplicate(type, OLD))) shouldBe true
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `the download index is rebuilt once a chapter was merged in`(type: Type) = runTest {
        val _ = type.chapter(sourceDir(type).dir(KEPT), CH1, "kept")
        val _ = type.chapter(sourceDir(type).dir(OLD), CH2, "old")

        val _ = downloads.carryFolders(listOf(duplicate(type, OLD)))

        when (type) {
            Type.MANGA -> verify { downloadCache.invalidateCache() }
            Type.NOVEL -> verify { novelCache.invalidate() }
        }
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `the download index is rebuilt once a folder moved`(type: Type) = runTest {
        val _ = sourceDir(type).dir(OLD).dir("Chapter 1")

        val _ = downloads.carryFolders(listOf(duplicate(type, OLD)))

        when (type) {
            Type.MANGA -> verify { downloadCache.invalidateCache() }
            Type.NOVEL -> verify { novelCache.invalidate() }
        }
    }

    /** Only manga looks its source up, and that waits for extensions to load, so it must not happen for nothing. */
    @Test
    fun `a manga whose copies shared a title does not wait for its source`() = runTest {
        val _ = downloads.carryFolders(listOf(duplicate(Type.MANGA, KEPT)))

        coVerify(exactly = 0) { val _ = sourceManager.getOrStub(any()) }
    }

    /** The folders merge by copy on a background pass; the queues are re-pointed in the migration, before restore. */
    @ParameterizedTest
    @EnumSource(Type::class)
    fun `re-pointing the queues moves no download folder`(type: Type) = runTest {
        val chapter = sourceDir(type).dir(OLD).dir("Chapter 1")

        downloads.remapQueues(listOf(duplicate(type, OLD)), emptyList())

        sourceDir(type).child(OLD)?.findFile("Chapter 1") shouldBeSameInstanceAs chapter.file
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a queued chapter of a merged-away copy is queued for the survivor`(type: Type) = runTest {
        existingChapters += 10L
        saveQueue(type, QueuedChapter(DISCARDED, 10L, 0))

        downloads.remapQueues(listOf(duplicate(type, OLD)), emptyList())

        savedQueue(type) shouldBe listOf(QueuedChapter(SURVIVOR, 10L, 0))
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a queued chapter merged into the survivor's with the same url follows it`(type: Type) = runTest {
        existingChapters += 20L
        saveQueue(type, QueuedChapter(DISCARDED, 11L, 0))

        downloads.remapQueues(listOf(duplicate(type, OLD)), listOf(MergedDuplicateChapter(type.contentType, 11L, 20L)))

        savedQueue(type) shouldBe listOf(QueuedChapter(SURVIVOR, 20L, 0))
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a queued chapter with no row left is dropped`(type: Type) = runTest {
        saveQueue(type, QueuedChapter(DISCARDED, 12L, 0))

        downloads.remapQueues(listOf(duplicate(type, OLD)), emptyList())

        savedQueue(type) shouldBe emptyList()
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a chapter queued on both copies is queued once, where it stood first`(type: Type) = runTest {
        existingChapters += 20L
        saveQueue(type, QueuedChapter(SURVIVOR, 20L, 1), QueuedChapter(DISCARDED, 11L, 0))

        downloads.remapQueues(listOf(duplicate(type, OLD)), listOf(MergedDuplicateChapter(type.contentType, 11L, 20L)))

        savedQueue(type) shouldBe listOf(QueuedChapter(SURVIVOR, 20L, 0))
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a merged-away copy of the other type leaves this queue alone`(type: Type) = runTest {
        existingChapters += 10L
        saveQueue(type, QueuedChapter(DISCARDED, 10L, 0))

        downloads.remapQueues(listOf(duplicate(type.other, OLD)), emptyList())

        savedQueue(type) shouldBe listOf(QueuedChapter(DISCARDED, 10L, 0))
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `of two merged-away copies the lower id takes the survivor's title`(type: Type) = runTest {
        val _ = type.chapter(sourceDir(type).dir(OLD), CH1, "lower")
        val _ = type.chapter(sourceDir(type).dir(OTHER), CH1, "higher")

        val _ = downloads.carryFolders(
            listOf(
                MergedDuplicate(type.contentType, DISCARDED + 1, SURVIVOR, OTHER),
                duplicate(type, OLD),
            ),
        )

        type.read(sourceDir(type).dir(KEPT), CH1) shouldBe "lower"
    }

    private fun duplicate(type: Type, discardedTitle: String) =
        MergedDuplicate(type.contentType, DISCARDED, SURVIVOR, discardedTitle)

    private fun sourceDir(type: Type): FakeDir = when (type) {
        Type.MANGA -> mangaRoot.dir("Src (EN)")
        Type.NOVEL -> novelRoot.dir(NOVEL_SOURCE)
    }

    private fun saveQueue(type: Type, vararg rows: QueuedChapter) = when (type) {
        Type.MANGA -> downloadStore.replacePersisted(emptyList(), rows.toList())
        Type.NOVEL -> novelStore.replacePersisted(emptyList(), rows.toList())
    }

    private fun savedQueue(type: Type): List<QueuedChapter> = when (type) {
        Type.MANGA -> downloadStore.persisted()
        Type.NOVEL -> novelStore.persisted()
    }.sortedBy { it.order }

    private fun freeSpace(bytes: Long) {
        mockkObject(DiskUtil)
        every { DiskUtil.getAvailableStorageSpace(any<UniFile>()) } returns bytes
    }

    @BeforeEach
    fun stubStatics() = stubUniFileStatics()

    @AfterEach
    fun tearDown() {
        unmockkObject(DiskUtil)
        unstubUniFileStatics()
    }

    /** How the fake storage writes: whole, throwing after the first byte, or silently a byte short. */
    enum class Writes { OK, FAIL, SHORT }

    /** A manga chapter is a folder of pages, a novel chapter one file; the name is the chapter's on disk. */
    enum class Type(val contentType: ContentType) {
        MANGA(ContentType.MANGA),
        NOVEL(ContentType.NOVELS),
        ;

        val other get() = if (this == MANGA) NOVEL else MANGA

        fun entryName(chapter: String): String = if (this == MANGA) chapter else "$chapter.html"

        fun chapter(dir: FakeDir, chapter: String, text: String) = when (this) {
            MANGA -> dir.dir(chapter).file(PAGE, text)
            NOVEL -> dir.file(entryName(chapter), text)
        }

        fun leftover(dir: FakeDir, chapter: String, text: String) = when (this) {
            MANGA -> dir.dir(entryName(chapter) + COPY_SUFFIX).file(PAGE, text)
            NOVEL -> dir.file(entryName(chapter) + COPY_SUFFIX, text)
        }

        fun read(dir: FakeDir, chapter: String): String? = when (this) {
            MANGA -> dir.node(chapter)?.node(PAGE)?.text()
            NOVEL -> dir.node(entryName(chapter))?.text()
        }
    }

    /**
     * A folder or file of the fake tree; [file] is the UniFile the code under test sees. Creating a name that exists
     * hands back what is there, as UniFile does, and a write goes through [writes].
     */
    inner class FakeDir(name: String, private val parent: FakeDir?, private val isDir: Boolean = true) {
        var name = name
            private set
        private val children = linkedMapOf<String, FakeDir>()
        private var bytes = ByteArray(0)

        val file: UniFile = mockk {
            every { this@mockk.name } answers { this@FakeDir.name }
            every { uri } returns mockk()
            every { isDirectory } returns isDir
            every { isFile } returns !isDir
            every { exists() } answers { parent == null || parent.children[this@FakeDir.name] === this@FakeDir }
            every { length() } answers { if (isDir) 0L else bytes.size.toLong() }
            every { parentFile } answers { parent?.file }
            every { findFile(any()) } answers {
                val asked = firstArg<String>()
                (children[asked] ?: children.entries.firstOrNull { caseBlind && it.key.equals(asked, true) }?.value)
                    ?.file
            }
            every { listFiles() } answers { if (isDir) children.values.map { it.file }.toTypedArray() else null }
            every { createDirectory(any()) } answers { create(firstArg(), directory = true)?.file }
            every { createFile(any()) } answers { create(firstArg(), directory = false)?.file }
            every { renameTo(any()) } answers { rename(firstArg()) }
            every { delete() } answers { parent?.children?.remove(this@FakeDir.name, this@FakeDir) == true }
            every { openInputStream() } answers { ByteArrayInputStream(bytes) }
            every { openOutputStream() } answers { output() }
        }

        fun dir(name: String): FakeDir = children.getOrPut(name) { FakeDir(name, this) }

        fun file(name: String, text: String): FakeDir =
            FakeDir(name, this, isDir = false).also {
                it.bytes = text.toByteArray()
                children[name] = it
            }

        fun node(name: String): FakeDir? = children[name]

        fun child(name: String): UniFile? = children[name]?.file

        fun names(): List<String> = children.keys.toList()

        fun text(): String = String(bytes)

        private fun create(name: String, directory: Boolean): FakeDir? {
            children[name]?.let { return it.takeIf { it.isDir == directory } }
            return FakeDir(name, this, directory).also { children[name] = it }
        }

        private fun output(): OutputStream = object : ByteArrayOutputStream() {
            override fun write(b: ByteArray, off: Int, len: Int) {
                if (writes == Writes.FAIL) {
                    super.write(b, off, 1)
                    bytes = toByteArray()
                    throw IOException("storage failed")
                }
                super.write(b, off, len)
                bytes = toByteArray()
            }

            override fun close() {
                if (writes == Writes.SHORT) bytes = bytes.copyOf(bytes.size - 1)
            }
        }

        // FileSystemProvider.renameDocument never replaces a sibling: it takes the first free "name (n)"
        private fun rename(requested: String): Boolean {
            val siblings = parent?.children ?: return false
            val target = generateSequence(0) { it + 1 }
                .map { if (it == 0) requested else "$requested ($it)" }
                .first { candidate ->
                    if (caseBlind) {
                        siblings.keys.none { it.equals(candidate, ignoreCase = true) }
                    } else {
                        candidate !in siblings || siblings[candidate] === this
                    }
                }
            siblings.remove(name)
            name = target
            siblings[target] = this
            return true
        }
    }

    private companion object {
        const val DISCARDED = 3L
        const val SURVIVOR = 7L
        const val SOURCE_ID = 1L
        const val TWIN_ID = 9001L
        const val NOVEL_SOURCE = "src"
        const val OLD = "Old Title"
        const val OTHER = "Other Title"
        const val KEPT = "Kept Title"
        const val CH1 = "Chapter 1_aaaaaa"
        const val CH2 = "Chapter 2_bbbbbb"
        const val PAGE = "001.jpg"
    }
}
