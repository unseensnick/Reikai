package reikai.presentation.browse

import eu.kanade.domain.manga.interactor.UpdateManga
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import reikai.domain.category.GetNovelCategories
import reikai.domain.db.PassThroughTransactions
import reikai.domain.entry.EntryId
import reikai.domain.library.CategorySortOrder
import reikai.domain.library.FakeLibraryHiddenRepository
import reikai.domain.manga.MangaChapterSettings
import reikai.domain.manga.MangaMergeManager
import reikai.domain.manga.MangaViewerFlagSettings
import reikai.domain.manga.RemoveMangaFromLibrary
import reikai.domain.merge.EntryMergeManager
import reikai.domain.novel.NovelChapterSettings
import reikai.domain.novel.NovelMergeManager
import reikai.domain.novel.NovelPreferences
import reikai.domain.novel.NovelRepository
import reikai.domain.novel.NovelViewerFlagSettings
import reikai.domain.novel.interactor.UpdateNovel
import reikai.domain.novel.model.Novel
import reikai.domain.novel.model.NovelUpdate
import reikai.domain.novel.model.NovelWithChapterCount
import reikai.domain.track.source.SourceTrackerDispatcher
import reikai.presentation.novel.browse.NovelLibraryAdder
import tachiyomi.domain.category.interactor.GetCategories
import tachiyomi.domain.category.interactor.SetMangaCategories
import tachiyomi.domain.category.model.Category
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.manga.interactor.GetManga
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.model.MangaUpdate
import tachiyomi.domain.manga.model.MangaWithChapterCount
import tachiyomi.domain.manga.repository.MangaRepository
import kotlin.time.Instant

fun libraryCategory(id: Long) = Category(id = id, name = "category $id", order = 0L, flags = 0L)

/** A merge manager with [groupIdByEntryId]'s entries grouped, offering grouping on add when [suggest] says. */
inline fun <reified T : EntryMergeManager> fakeGrouping(
    groupIdByEntryId: Map<Long, Long> = emptyMap(),
    suggest: Boolean = false,
): T = mockk(relaxed = true) {
    coEvery { groupIdsFor(any()) } answers {
        firstArg<List<Long>>().mapNotNull { id -> groupIdByEntryId[id]?.let { id to it } }.toMap()
    }
    every { suggestGroupingOnAdd } returns suggest
    // Library groups are not modelled here: every entry's category write reaches only itself.
    coEvery { computeRelatedIds(any()) } answers { longArrayOf(firstArg()) }
}

/**
 * A manga library in memory behind the real [MangaLibraryAdder] and [UpdateManga], so a test adds the
 * way the app does and reads back what landed. Every read sees the table as it is now, as the
 * database would, which is what a stale list snapshot is tested against.
 */
class FakeMangaLibrary(
    userCategories: List<Category> = emptyList(),
    defaultCategoryId: Int = -1,
    mergeManager: MangaMergeManager = fakeGrouping(),
    categorySortOrder: CategorySortOrder = CategorySortOrder.MANUAL,
) {

    private val table = MutableStateFlow<Map<Long, Manga>>(emptyMap())
    val rows: Map<Long, Manga> get() = table.value
    val favorites: Flow<List<Manga>> = table.map { rows -> rows.values.filter { it.favorite } }
    val updates = mutableListOf<MangaUpdate>()
    val favoriteWrites = mutableListOf<Long>()
    val filed = mutableMapOf<Long, List<Long>>()
    val chapterDefaultsStamped = mutableSetOf<Long>()
    val trackersBound = mutableSetOf<Long>()

    /** The rows the duplicate lookup lists, while they are in the library. */
    val duplicateIds = mutableSetOf<Long>()

    /** Rows whose favorite write the database refuses, answering false as a failed update does. */
    val refusedFavoriteWrites = mutableSetOf<Long>()

    /** Runs before every category write lands, so a test can hold an add between its favorite and its filing. */
    var beforeFiling: suspend () -> Unit = {}

    /** Stores [id] in or out of the library, filed under [categories], and answers the stored row. */
    @IgnorableReturnValue
    fun put(id: Long, favorite: Boolean, categories: List<Long> = emptyList()): Manga {
        filed[id] = categories
        return insert(
            Manga.create().copy(
                id = id,
                url = "/$id",
                source = SOURCE_ID,
                favoriteAt = Instant.fromEpochMilliseconds(100L).takeIf {
                    favorite
                },
            ),
        )
    }

    /** Stores [row] as it is, the way a source result reaches the table. */
    @IgnorableReturnValue
    fun insert(row: Manga): Manga = row.also { table.update { rows -> rows + (row.id to row) } }

    val libraryPreferences: LibraryPreferences = mockk(relaxed = true) {
        every { defaultCategory } returns mockk { every { get() } returns defaultCategoryId }
    }

    private val repository = mockk<MangaRepository> {
        coEvery { update(any()) } answers { write(firstArg()) }
        coEvery { updateAll(any()) } answers { firstArg<List<MangaUpdate>>().all(::write) }
    }

    private fun write(update: MangaUpdate): Boolean {
        val row = rows[update.id] ?: return false
        if (update.isSet(MangaUpdate::favoriteAt) && update.id in refusedFavoriteWrites) return false
        updates += update
        if (update.isSet(MangaUpdate::favoriteAt)) {
            favoriteWrites += update.id
            insert(row.copy(favoriteAt = update.favoriteAt))
        }
        return true
    }

    /** Every add or removal an extension syncing to its own site was told of, in order. */
    val toldSourceTracker = mutableListOf<Pair<EntryId, Boolean>>()

    private val sourceTracker = mockk<SourceTrackerDispatcher>(relaxed = true) {
        every { favoriteChanged(any(), any()) } answers { toldSourceTracker += firstArg<EntryId>() to secondArg() }
    }

    val updateManga = UpdateManga(mangaRepository = repository, fetchInterval = mockk(), sourceTracker = sourceTracker)

    val getCategories: GetCategories = mockk {
        every { subscribe() } returns flowOf(userCategories)
        coEvery { await() } returns userCategories
        coEvery { await(any<Long>()) } answers { filed[firstArg()].orEmpty().map(::libraryCategory) }
    }

    val getManga = mockk<GetManga> {
        coEvery { await(any<Long>()) } answers { rows[firstArg()] }
        coEvery { awaitAll(any()) } answers { firstArg<Collection<Long>>().mapNotNull { rows[it] } }
    }

    val setMangaCategories: SetMangaCategories =
        mockk {
            coEvery { await(any(), any()) } coAnswers {
                beforeFiling()
                filed[firstArg()] = secondArg()
            }
        }

    val removal = RemoveMangaFromLibrary(
        mergeManager = mergeManager,
        sourceTracker = sourceTracker,
        hidden = FakeLibraryHiddenRepository(),
        getManga = getManga,
        updateManga = updateManga,
        coverCache = mockk(relaxed = true),
        localVolumes = { mockk(relaxed = true) },
    )

    val adder = MangaLibraryAdder(
        sourceManager = mockk(relaxed = true),
        libraryPreferences = libraryPreferences,
        getCategories = getCategories,
        getDuplicateLibraryManga = mockk {
            coEvery { this@mockk.invoke(any()) } answers {
                rows.values.filter { it.favorite && it.id in duplicateIds }.map { MangaWithChapterCount(it, 0L) }
            }
        },
        getManga = getManga,
        setMangaCategories = setMangaCategories,
        setMangaDefaultChapterFlags = mockk {
            coEvery { await(any()) } answers { chapterDefaultsStamped += firstArg<Manga>().id }
        },
        updateManga = updateManga,
        autoBindOnAdd = mockk { every { manga(any(), any()) } answers { trackersBound += firstArg<Manga>().id } },
        mergeManager = mergeManager,
        transactions = PassThroughTransactions,
        reikaiLibraryPreferences = mockk {
            every { this@mockk.categorySortOrder } returns mockk { every { get() } returns categorySortOrder }
        },
        removeMangaFromLibrary = removal,
        chapterSettings = MangaChapterSettings(mockk(relaxed = true)),
        viewerFlagSettings = MangaViewerFlagSettings(mockk(relaxed = true)),
    )

    companion object {
        const val SOURCE_ID = 99L
    }
}

/** The novel half of [FakeMangaLibrary]: the real [NovelLibraryAdder] and [UpdateNovel] over rows in memory. */
class FakeNovelLibrary(
    userCategories: List<Category> = emptyList(),
    defaultCategoryId: Int = -1,
    mergeManager: NovelMergeManager = fakeGrouping(),
) {

    val rows = mutableMapOf<Long, Novel>()
    val favoriteWrites = mutableListOf<Long>()
    val filed = mutableMapOf<Long, List<Long>>()

    /** The rows the duplicate lookup lists, while they are in the library. */
    val duplicateIds = mutableSetOf<Long>()

    /** Rows whose favorite write the database refuses, answering false as a failed update does. */
    val refusedFavoriteWrites = mutableSetOf<Long>()

    /** Runs before every category write lands, so a test can hold an add between its favorite and its filing. */
    var beforeFiling: suspend () -> Unit = {}

    @IgnorableReturnValue
    fun put(id: Long, path: String, favorite: Boolean, categories: List<Long> = emptyList()): Novel {
        val row = Novel.create().copy(
            id = id,
            source = SOURCE_ID,
            url = path,
            favoriteAt = Instant.fromEpochMilliseconds(100L).takeIf {
                favorite
            },
        )
        rows[id] = row
        filed[id] = categories
        return row
    }

    val novelPreferences: NovelPreferences = mockk(relaxed = true) {
        every { defaultNovelCategory() } returns mockk { every { get() } returns defaultCategoryId }
    }

    private val repository = mockk<NovelRepository> {
        coEvery { getById(any()) } answers { rows[firstArg()] }
        coEvery { getByUrlAndSource(any(), any()) } answers {
            rows.values.firstOrNull { it.url == firstArg<String>() && it.source == secondArg<String>() }
        }
        coEvery { insertOrGet(any()) } answers {
            val novel = firstArg<Novel>()
            rows.values.firstOrNull { it.url == novel.url && it.source == novel.source }
                ?: novel.copy(id = (rows.keys.maxOrNull() ?: 0L) + 1).also { rows[it.id] = it }
        }
        coEvery { update(any<NovelUpdate>()) } answers {
            val update = firstArg<NovelUpdate>()
            val row = rows[update.id] ?: return@answers false
            if (update.isSet(NovelUpdate::favoriteAt) && update.id in refusedFavoriteWrites) return@answers false
            if (update.isSet(NovelUpdate::favoriteAt)) {
                favoriteWrites += update.id
                rows[update.id] = row.copy(favoriteAt = update.favoriteAt)
            }
            true
        }
        coEvery { getDuplicateLibraryNovel(any(), any()) } answers {
            rows.values.filter { it.favorite && it.id in duplicateIds }.map { NovelWithChapterCount(it, 0L) }
        }
    }

    val adder = NovelLibraryAdder(
        novelRepository = repository,
        manager = mockk(relaxed = true),
        getNovelCategories = mockk<GetNovelCategories> {
            coEvery { await() } returns userCategories
            coEvery { awaitByNovelId(any()) } answers { filed[firstArg()].orEmpty().map(::libraryCategory) }
        },
        setNovelCategories = mockk {
            coEvery { await(any(), any()) } coAnswers {
                beforeFiling()
                filed[firstArg()!!] = secondArg()
            }
        },
        updateNovel = UpdateNovel(novelRepository = repository, sourceTracker = mockk(relaxed = true)),
        novelPreferences = novelPreferences,
        mergeManager = mergeManager,
        transactions = PassThroughTransactions,
        reikaiLibraryPreferences = mockk {
            every { categorySortOrder } returns
                mockk { every { get() } returns CategorySortOrder.MANUAL }
        },
        autoBindOnAdd = mockk(relaxed = true),
        removeNovelsFromLibrary = mockk {
            coEvery { await(any()) } answers {
                firstArg<List<Long>>().onEach { id -> rows[id]?.let { rows[id] = it.copy(favoriteAt = null) } }
            }
        },
        chapterSettings = NovelChapterSettings(mockk(relaxed = true)),
        viewerFlagSettings = NovelViewerFlagSettings(mockk(relaxed = true)),
    )

    companion object {
        const val SOURCE_ID = "src"
    }
}
