package reikai.domain.library

import android.content.Context
import eu.kanade.domain.manga.interactor.UpdateManga
import eu.kanade.tachiyomi.data.cache.CoverCache
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import reikai.domain.entry.CoverColors
import reikai.domain.entry.EntryId
import reikai.domain.entry.signedKey
import reikai.domain.local.LocalVolumeHandBack
import reikai.domain.manga.MangaMergeManager
import reikai.domain.manga.RemoveMangaFromLibrary
import reikai.domain.novel.NovelMergeManager
import reikai.domain.novel.NovelRepository
import reikai.domain.novel.interactor.RemoveNovelsFromLibrary
import reikai.domain.novel.model.Novel
import reikai.domain.novel.model.NovelUpdate
import reikai.domain.track.source.SourceTrackerDispatcher
import reikai.novel.local.LocalNovelSource
import reikai.util.idleAppScope
import tachiyomi.domain.manga.interactor.GetManga
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.model.MangaUpdate
import tachiyomi.domain.manga.repository.MangaRepository
import tachiyomi.source.local.LocalSource
import java.io.File
import kotlin.time.Instant

/**
 * The one library removal both content types and every surface take entries out through, run over each
 * type's half against rows in memory and a real cover cache on disk. Mihon's heart order: the write,
 * then the covers, with no new cover stamp so the cover on screen does not reload.
 */
class EntryLibraryRemovalConformanceTest {

    @TempDir
    lateinit var dir: File

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `a removed entry leaves the library`(type: StoredType) = runTest {
        val table = table(type).apply { put(ID) }

        val _ = table.removal.await(listOf(ID))

        table.favoriteAt(ID) shouldBe null
    }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `the tracker hand-out runs while the entry is still in the library`(type: StoredType) = runTest {
        val table = table(type).apply { put(ID) }

        val _ = table.removal.await(listOf(ID))

        table.inLibraryAtHandOut shouldBe listOf(true)
    }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `the source's own tracker hears the removal`(type: StoredType) = runTest {
        val table = table(type).apply { put(ID) }

        val _ = table.removal.await(listOf(ID))

        table.toldSourceTracker shouldBe listOf(table.entryId(ID) to false)
    }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `a removed entry loses its cached cover`(type: StoredType) = runTest {
        val table = table(type).apply { put(ID) }
        val cover = table.cachedCover(ID).also { it.writeText("x") }

        val _ = table.removal.await(listOf(ID))

        cover.exists() shouldBe false
    }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `a removed entry loses its custom cover`(type: StoredType) = runTest {
        val table = table(type).apply { put(ID) }
        val custom = table.cache.getCustomCoverFile(table.entryId(ID)).also { it.writeText("x") }

        val _ = table.removal.await(listOf(ID))

        custom.exists() shouldBe false
    }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `a removed local entry keeps its custom cover`(type: StoredType) = runTest {
        val table = table(type).apply { put(ID, local = true) }
        val custom = table.cache.getCustomCoverFile(table.entryId(ID)).also { it.writeText("x") }

        val _ = table.removal.await(listOf(ID))

        custom.exists() shouldBe true
    }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `deleting a cover leaves the cover stamp alone`(type: StoredType) = runTest {
        val table = table(type).apply { put(ID) }
        table.cachedCover(ID).writeText("x")

        val _ = table.removal.await(listOf(ID))

        table.coverStamps shouldBe emptyList()
    }

    /** No cover load follows a removal, so the removal itself moves the colour under the browse cap. */
    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `a removed entry's cover colour is evicted by browsing past the cap`(type: StoredType) = runTest {
        val table = table(type).apply { put(ID) }
        val key = table.entryId(ID).signedKey()
        CoverColors.put(key, COLOR, inLibrary = true)

        val _ = table.removal.await(listOf(ID))
        (1L..CoverColors.CAP).forEach { CoverColors.put(BROWSE_BASE + it, COLOR, inLibrary = false) }

        CoverColors[key] shouldBe null
    }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `an undone removal keeps the cover colour past the browse cap`(type: StoredType) = runTest {
        val table = table(type).apply { put(ID) }
        val key = table.entryId(ID).signedKey()
        CoverColors.put(key, COLOR, inLibrary = true)

        val _ = table.removal.restore(table.removal.takeOut(listOf(ID)), emptySet())
        (1L..CoverColors.CAP).forEach { CoverColors.put(BROWSE_BASE + it, COLOR, inLibrary = false) }

        CoverColors[key] shouldBe COLOR
    }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `a refused write takes none of the batch out`(type: StoredType) = runTest {
        val table = table(type).apply {
            put(ID)
            put(OTHER_ID)
            refusedIds += OTHER_ID
        }

        val _ = table.removal.await(listOf(ID, OTHER_ID))

        table.favoriteAt(ID) shouldBe JOINED_AT
    }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `a refused write keeps the covers`(type: StoredType) = runTest {
        val table = table(type).apply {
            put(ID)
            refusedIds += ID
        }
        val cover = table.cachedCover(ID).also { it.writeText("x") }

        val _ = table.removal.await(listOf(ID))

        cover.exists() shouldBe true
    }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `a refused write tells the source's own tracker nothing`(type: StoredType) = runTest {
        val table = table(type).apply {
            put(ID)
            refusedIds += ID
        }

        val _ = table.removal.await(listOf(ID))

        table.toldSourceTracker shouldBe emptyList()
    }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `an undo tells the source's own tracker the entry is back`(type: StoredType) = runTest {
        val table = table(type).apply { put(ID) }

        val _ = table.removal.restore(table.removal.takeOut(listOf(ID)), emptySet())

        table.toldSourceTracker shouldBe listOf(table.entryId(ID) to false, table.entryId(ID) to true)
    }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `an entry outside the library is not taken out again`(type: StoredType) = runTest {
        val table = table(type).apply { put(ID, joinedAt = null) }

        table.removal.await(listOf(ID)) shouldBe emptyList()
    }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `taking out leaves the covers for the undo window`(type: StoredType) = runTest {
        val table = table(type).apply { put(ID) }
        val cover = table.cachedCover(ID).also { it.writeText("x") }

        val _ = table.removal.takeOut(listOf(ID))

        cover.exists() shouldBe true
    }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `an undo puts back the date the entry joined the library`(type: StoredType) = runTest {
        val table = table(type).apply { put(ID) }

        val _ = table.removal.restore(table.removal.takeOut(listOf(ID)), emptySet())

        table.favoriteAt(ID) shouldBe JOINED_AT
    }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `a removal made final hands a local series' volumes in other folders back`(type: StoredType) = runTest {
        val table = table(type).apply { put(ID) }

        val _ = table.removal.await(listOf(ID))

        table.handedBack shouldBe listOf(type to listOf(ID))
    }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `an undone removal hands nothing back`(type: StoredType) = runTest {
        val table = table(type).apply { put(ID) }

        val _ = table.removal.restore(table.removal.takeOut(listOf(ID)), emptySet())

        table.handedBack shouldBe emptyList()
    }

    private fun table(type: StoredType): Table = when (type) {
        StoredType.MANGA -> MangaTable(coverCache())
        StoredType.NOVELS -> NovelTable(coverCache())
    }

    private fun coverCache(): CoverCache {
        val context = mockk<Context> {
            every { getExternalFilesDir(any()) } answers { File(dir, firstArg<String>()).also { it.mkdirs() } }
        }
        return CoverCache(idleAppScope(), context)
    }

    /** One content type's rows, with what the removal told the trackers and wrote. */
    private abstract class Table(val cache: CoverCache) {
        val refusedIds = mutableSetOf<Long>()
        val hidden = FakeLibraryHiddenRepository()
        val coverStamps = mutableListOf<Long>()
        val inLibraryAtHandOut = mutableListOf<Boolean>()
        val toldSourceTracker = mutableListOf<Pair<EntryId, Boolean>>()
        val handedBack = mutableListOf<Pair<StoredType, List<Long>>>()

        protected val localVolumes = object : LocalVolumeHandBack {
            override suspend fun handBack(type: StoredType, ids: List<Long>) {
                handedBack += type to ids
            }
        }

        protected val sourceTracker = mockk<SourceTrackerDispatcher> {
            every { favoriteChanged(any(), any()) } answers { toldSourceTracker += firstArg<EntryId>() to secondArg() }
        }

        abstract val removal: EntryLibraryRemoval
        abstract fun entryId(id: Long): EntryId
        abstract fun put(id: Long, joinedAt: Instant? = JOINED_AT, local: Boolean = false)
        abstract fun favoriteAt(id: Long): Instant?
        abstract fun cachedCover(id: Long): File

        protected fun handingOut(ids: List<Long>) {
            ids.forEach { inLibraryAtHandOut += favoriteAt(it) != null }
        }
    }

    private class MangaTable(cache: CoverCache) : Table(cache) {
        private val rows = mutableMapOf<Long, Manga>()

        private val repository = mockk<MangaRepository> {
            coEvery { updateAll(any()) } answers {
                val updates = firstArg<List<MangaUpdate>>()
                if (updates.any { it.id in refusedIds }) return@answers false
                updates.forEach { rows[it.id] = rows.getValue(it.id).copy(favoriteAt = it.favoriteAt) }
                true
            }
            coEvery { update(any()) } answers {
                val update = firstArg<MangaUpdate>()
                if (update.isSet(MangaUpdate::coverLastModified)) coverStamps += update.id
                true
            }
        }

        override val removal = RemoveMangaFromLibrary(
            mergeManager = mockk<MangaMergeManager> {
                coEvery { handOutTrackersBeforeRemoval(any()) } answers { handingOut(firstArg()) }
                coEvery { groupLibraryMembers(any()) } answers { listOf(firstArg()) }
            },
            sourceTracker = sourceTracker,
            hidden = hidden,
            getManga = mockk<GetManga> {
                coEvery { awaitAll(any()) } answers { firstArg<Collection<Long>>().mapNotNull { rows[it] } }
            },
            updateManga = UpdateManga(repository, mockk(), mockk(relaxed = true)),
            coverCache = cache,
            localVolumes = { localVolumes },
        )

        override fun entryId(id: Long) = EntryId.Manga(id)

        override fun put(id: Long, joinedAt: Instant?, local: Boolean) {
            rows[id] =
                Manga.create().copy(
                    id = id,
                    source = if (local) LocalSource.ID else 99L,
                    thumbnailUrl = "https://example.org/$id.jpg",
                    favoriteAt = joinedAt,
                )
        }

        override fun favoriteAt(id: Long) = rows.getValue(id).favoriteAt

        override fun cachedCover(id: Long) = cache.getCoverFile(rows.getValue(id).thumbnailUrl)!!
    }

    private class NovelTable(cache: CoverCache) : Table(cache) {
        private val rows = mutableMapOf<Long, Novel>()

        private val repository = mockk<NovelRepository> {
            coEvery { getById(any()) } answers { rows[firstArg()] }
            coEvery { getByIds(any()) } answers { firstArg<List<Long>>().mapNotNull { rows[it] } }
            coEvery { updateAll(any()) } answers {
                val updates = firstArg<List<NovelUpdate>>()
                if (updates.any { it.id in refusedIds }) return@answers false
                updates.forEach { rows[it.id] = rows.getValue(it.id).copy(favoriteAt = it.favoriteAt) }
                true
            }
            coEvery { update(any<NovelUpdate>()) } answers {
                val update = firstArg<NovelUpdate>()
                if (update.isSet(NovelUpdate::coverLastModified)) coverStamps += update.id
                true
            }
        }

        override val removal = RemoveNovelsFromLibrary(
            mergeManager = mockk<NovelMergeManager> {
                coEvery { handOutTrackersBeforeRemoval(any()) } answers { handingOut(firstArg()) }
                coEvery { groupLibraryMembers(any()) } answers { listOf(firstArg()) }
            },
            sourceTracker = sourceTracker,
            hidden = hidden,
            novelRepository = repository,
            coverCache = cache,
            localVolumes = { localVolumes },
        )

        override fun entryId(id: Long) = EntryId.Novel(id)

        override fun put(id: Long, joinedAt: Instant?, local: Boolean) {
            rows[id] = Novel.create().copy(
                id = id,
                source = if (local) LocalNovelSource.ID else "plugin",
                thumbnailUrl = "https://example.org/$id.jpg",
                favoriteAt = joinedAt,
            )
        }

        override fun favoriteAt(id: Long) = rows.getValue(id).favoriteAt

        override fun cachedCover(id: Long) = cache.getCoverFile(rows.getValue(id).thumbnailUrl)!!
    }

    private companion object {
        const val ID = 5L
        const val OTHER_ID = 6L
        val JOINED_AT = Instant.fromEpochMilliseconds(100L)
        const val COLOR = 0x123456
        const val BROWSE_BASE = 10_000L
    }

    @AfterEach
    fun clearColors() {
        CoverColors.clear()
    }
}
