package reikai.presentation.recommendation.browse

import android.content.Context
import androidx.lifecycle.viewModelScope
import eu.kanade.tachiyomi.data.track.TrackerManager
import eu.kanade.tachiyomi.source.model.SManga
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.RegisterExtension
import reikai.domain.library.CategorySortOrder
import reikai.domain.manga.MangaMergeManager
import reikai.domain.recommendation.BuildRecommendationHideFilter
import reikai.domain.recommendation.EnabledRecommendationStreams
import reikai.domain.recommendation.PrepareRecommendationAssembly
import reikai.domain.recommendation.RECOMMENDS_SOURCE
import reikai.domain.recommendation.RecommendationAssembly
import reikai.domain.recommendation.RecommendationHideFilter
import reikai.domain.recommendation.RecommendationOrigin
import reikai.domain.recommendation.RecommendationRanker
import reikai.domain.recommendation.ReikaiRecommendationPreferences
import reikai.domain.recommendation.RelatedLibraryKeys
import reikai.domain.recommendation.RelatedMangaCache
import reikai.domain.recommendation.RelatedMangaCandidate
import reikai.domain.recommendation.RelatedPool
import reikai.domain.recommendation.TitleNormalizer
import reikai.domain.recommendation.taste.TasteProfile
import reikai.presentation.MainDispatcherExtension
import reikai.presentation.browse.FakeMangaLibrary
import reikai.presentation.recents.EmittingPreferenceStore
import reikai.util.restubDefaultDispatcher
import reikai.util.virtualDispatchers
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.domain.category.model.Category
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.manga.interactor.GetFavorites
import tachiyomi.domain.manga.model.CustomMangaInfo
import tachiyomi.domain.manga.model.Manga
import tachiyomi.i18n.MR
import kotlin.time.Instant

class RelatedMangasBrowseViewModelTest {

    // Every model is tracked: its load collects the pool and the library on IO for as long as it lives.
    @JvmField
    @RegisterExtension
    val main = MainDispatcherExtension()

    @BeforeEach
    fun setUp() {
        // Spied, not stubbed: unstubbed lookups run as before, and a case can check the message it asked for.
        mockkStatic(LOCALIZE)
        // The model loads on IO, which this puts on the test scheduler beside Main.
        virtualDispatchers(UnconfinedTestDispatcher())
    }

    @AfterEach
    fun tearDown() {
        unmockkStatic(LOCALIZE)
        // Main stays set, so the extension can stop the models on it before it resets Main.
        unmockkStatic(Dispatchers::class)
    }

    /** Tracker-origin, so an add skips it without resolving anything and goes straight to finishing. */
    private fun candidate(
        url: String,
        sourceId: Long = RECOMMENDS_SOURCE,
        title: String = url,
        origin: RecommendationOrigin = RecommendationOrigin.Tracker("tracker"),
    ) = RelatedMangaCandidate(
        sourceId = sourceId,
        manga = SManga.create().apply {
            this.url = url
            this.title = title
        },
        origin = origin,
        trackerId = ANILIST_ID,
    )

    private val trackerManager: TrackerManager = mockk {
        every { aniList.id } returns ANILIST_ID
        every { myAnimeList.id } returns 2L
        every { mangaUpdates.id } returns 3L
        every { shikimori.id } returns 4L
    }

    /** The library, as a live table: a favourite write lands here and every read sees it. */
    private var library = FakeMangaLibrary()

    // One stored row per url, numbered from 10 in the order the grid resolves them.
    private val localIds = mutableMapOf<String, Long>()

    // Emitting, so a preference written while the grid is open reaches a model that follows it.
    private val store = EmittingPreferenceStore()

    private val getFavorites: GetFavorites = mockk {
        coEvery { await() } answers { library.rows.values.filter { it.favorite } }
        every { subscribe(any()) } answers
            { library.favorites.map { list -> list.filter { it.source == firstArg<Long>() } } }
    }

    private fun hiding(titles: Set<String>): PrepareRecommendationAssembly = mockk {
        coEvery { await() } returns RecommendationAssembly(
            RecommendationHideFilter(
                RecommendationHideFilter.Index.EMPTY,
                hidesInLibrary = false,
                RecommendationHideFilter.Index(emptySet(), emptySet(), emptySet(), emptySet(), titles),
                anilistTrackerId = ANILIST_ID,
                malTrackerId = 2L,
            ),
            RecommendationRanker(),
            TasteProfile.EMPTY,
            EnabledRecommendationStreams(setOf(ANILIST_ID), crossRecs = true, tagSearch = true),
        )
    }

    /** The assembly as the app builds it, reading the library above and the recommendation settings. */
    private fun assemblyFromLibrary(): PrepareRecommendationAssembly {
        val preferences = ReikaiRecommendationPreferences(store)
        return PrepareRecommendationAssembly(
            preferences = preferences,
            getTasteProfile = mockk { coEvery { await() } returns TasteProfile.EMPTY },
            buildHideFilter = BuildRecommendationHideFilter(
                getFavorites = getFavorites,
                getTracksPerManga = mockk { every { subscribe() } returns flowOf(emptyMap()) },
                repository = mockk { coEvery { getAll() } returns emptyList() },
                preferences = preferences,
                localTrackStatusMapper = mockk(),
                trackerManager = trackerManager,
            ),
            trackerManager = trackerManager,
        )
    }

    private fun viewModel(
        cache: RelatedMangaCache = RelatedMangaCache().apply {
            put(MANGA_ID, RelatedPool(listOf(candidate("a"), candidate("b")), emptyMap()))
        },
        assembly: PrepareRecommendationAssembly = hiding(emptySet()),
    ): RelatedMangasBrowseViewModel = main.track(
        RelatedMangasBrowseViewModel(
            mangaId = MANGA_ID,
            context = mockk(relaxed = true),
            relatedMangaCache = cache,
            relatedLibraryKeys = RelatedLibraryKeys(getFavorites),
            libraryAdder = library.adder,
            networkToLocalManga = mockk {
                coEvery { this@mockk.invoke(any<Manga>()) } answers {
                    val manga = firstArg<Manga>()
                    library.insert(manga.copy(id = localIds.getOrPut(manga.url) { 10L + localIds.size }))
                }
            },
            libraryPreferences = LibraryPreferences(store),
            prepareRecommendationAssembly = assembly,
            getManga = mockk { every { subscribe(MANGA_ID) } returns titles },
            getCustomMangaInfo = mockk { every { subscribe(MANGA_ID) } returns customInfo },
            appScope = appScope,
        ),
    ).also { restubDefaultDispatcher() }

    private val titles = MutableStateFlow(Manga.create().copy(id = MANGA_ID, title = "Before"))

    private val customInfo = MutableStateFlow<CustomMangaInfo?>(null)

    // Apart from the screen's, so a case can close the screen and still see what the app scope finishes.
    // Built on first use, after setUp, so it takes the virtual IO.
    private val appScope by lazy { CoroutineScope(SupervisorJob() + Dispatchers.IO) }

    @Test
    fun `a selection an add cleared does not come back with the next pick`() = runTest {
        val viewModel = viewModel()
        viewModel.state.first { it.items.size == 2 }
        viewModel.toggleSelection("a")
        viewModel.addSelectedToLibrary()
        viewModel.state.first { it.selectedUrls.isEmpty() }

        viewModel.toggleSelection("b")

        viewModel.state.value.selectedUrls shouldBe setOf("b")
    }

    @Test
    fun `the title is the manga's current one, edits included`() = runTest {
        val viewModel = viewModel()
        viewModel.state.first { it.title == "Before" }

        titles.value = titles.value.copy(title = "After")

        viewModel.state.first { it.title == "After" }.title shouldBe "After"
    }

    @Test
    fun `the title is the one Edit info set`() = runTest {
        val viewModel = viewModel()
        viewModel.state.first { it.title == "Before" }

        customInfo.value = CustomMangaInfo(MANGA_ID, title = "Edited")

        viewModel.state.first { it.title == "Edited" }.title shouldBe "Edited"
    }

    /** Held at the first title's filing while the screen closes, then let go. */
    @Test
    fun `leaving See all mid-batch still adds the rest`() = runTest {
        val viewModel = viewModel()
        val rows = listOf(10L, 11L).map {
            library.insert(Manga.create().copy(id = it, url = "$it", source = SOURCE_ID))
        }
        val held = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        library.beforeFiling = {
            if (held.complete(Unit)) release.await()
        }

        viewModel.confirmCategories(rows, listOf(X), skipped = 0)
        held.await()
        viewModel.viewModelScope.cancel()
        release.complete(Unit)
        appScope.coroutineContext.job.children.toList().joinAll()

        library.filed.keys shouldBe setOf(10L, 11L)
    }

    @Test
    fun `with no load behind it the grid settles on the empty state`() = runTest {
        val viewModel = viewModel(cache = RelatedMangaCache())

        viewModel.state.first { it.content != RelatedMangasBrowseViewModel.Content.Loading }.content shouldBe
            RelatedMangasBrowseViewModel.Content.Empty(hiddenCount = 0)
    }

    @Test
    fun `an added title stays marked in the library when the pool updates`() = runTest {
        val cache = RelatedMangaCache().apply {
            val _ = put(MANGA_ID, RelatedPool(listOf(candidate("a", SOURCE_ID)), emptyMap()), isComplete = false)
        }
        val viewModel = viewModel(cache = cache)
        viewModel.state.first { it.items.isNotEmpty() }
        viewModel.toggleSelection("a")
        viewModel.addSelectedToLibrary()
        // The favourite write reaches the grid through the library's own subscription, on IO, so the
        // cleared selection can land first. Updating the pool before the mark lands races the two.
        viewModel.state.first { it.selectedUrls.isEmpty() && it.items.single().inLibrary }

        val _ = cache.put(
            MANGA_ID,
            RelatedPool(listOf(candidate("a", SOURCE_ID), candidate("b", SOURCE_ID)), emptyMap()),
        )

        viewModel.state.first { it.items.size == 2 }
            .items.first { it.candidate.manga.url == "a" }.inLibrary shouldBe true
    }

    @Test
    fun `a related add stamps the default chapter settings`() = runTest {
        val cache = RelatedMangaCache().apply {
            val _ = put(MANGA_ID, RelatedPool(listOf(candidate("a", SOURCE_ID)), emptyMap()))
        }
        val viewModel = viewModel(cache = cache)
        viewModel.state.first { it.items.isNotEmpty() }
        viewModel.toggleSelection("a")
        viewModel.addSelectedToLibrary()
        viewModel.state.first { it.selectedUrls.isEmpty() }

        library.chapterDefaultsStamped shouldBe setOf(10L)
    }

    @Test
    fun `a pool your filters hide completely says how many are hidden`() = runTest {
        val viewModel =
            viewModel(assembly = hiding(setOf(TitleNormalizer.normalize("a"), TitleNormalizer.normalize("b"))))

        viewModel.state.first { it.items.size == 2 }.content shouldBe
            RelatedMangasBrowseViewModel.Content.Empty(hiddenCount = 2)
    }

    @Test
    fun `a library title the source lists under another url is marked in the library`() = runTest {
        library.insert(
            Manga.create().copy(
                id = 26L,
                url = "/series/1/Slug",
                source = SOURCE_ID,
                title = "Series",
                favoriteAt = Instant.fromEpochMilliseconds(1L),
            ),
        )
        val cache = RelatedMangaCache().apply {
            val _ = put(MANGA_ID, RelatedPool(listOf(candidate("/series/1", SOURCE_ID, title = "Series")), emptyMap()))
        }
        val viewModel = viewModel(cache = cache, assembly = assemblyFromLibrary())

        viewModel.state.first { it.items.isNotEmpty() }.items.single().inLibrary shouldBe true
    }

    /** The badge already calls it in the library, so adding it would file the series twice. */
    @Test
    fun `a bulk add leaves out a title marked in the library under another url`() = runTest {
        library.insert(
            Manga.create().copy(
                id = 26L,
                url = "/series/1/Slug",
                source = SOURCE_ID,
                title = "Series",
                favoriteAt = Instant.fromEpochMilliseconds(1L),
            ),
        )
        val cache = RelatedMangaCache().apply {
            val _ = put(MANGA_ID, RelatedPool(listOf(candidate("/series/1", SOURCE_ID, title = "Series")), emptyMap()))
        }
        val viewModel = viewModel(cache = cache, assembly = assemblyFromLibrary())
        viewModel.state.first { it.items.isNotEmpty() }
        viewModel.toggleSelection("/series/1")

        viewModel.addSelectedToLibrary()
        viewModel.state.first { it.selectedUrls.isEmpty() }

        library.rows.values.filter { it.favorite }.map { it.id } shouldBe listOf(26L)
    }

    @Test
    fun `with the library filter on a library title under another url is hidden`() = runTest {
        ReikaiRecommendationPreferences(store).hideInLibraryRecommendations.set(true)
        library.insert(
            Manga.create().copy(
                id = 26L,
                url = "/series/1/Slug",
                source = SOURCE_ID,
                title = "Series",
                favoriteAt = Instant.fromEpochMilliseconds(1L),
            ),
        )
        val cache = RelatedMangaCache().apply {
            val _ = put(MANGA_ID, RelatedPool(listOf(candidate("/series/1", SOURCE_ID, title = "Series")), emptyMap()))
        }
        val viewModel = viewModel(cache = cache, assembly = assemblyFromLibrary())

        viewModel.state.first { it.items.isNotEmpty() }.content shouldBe
            RelatedMangasBrowseViewModel.Content.Empty(hiddenCount = 1)
    }

    /** b resolves second, to row 11, whose favorite write the library refuses. */
    @Test
    fun `a title whose library write fails is not counted as added`() = runTest {
        library.refusedFavoriteWrites += 11L
        val cache = RelatedMangaCache().apply {
            val _ = put(MANGA_ID, RelatedPool(listOf(candidate("a", SOURCE_ID), candidate("b", SOURCE_ID)), emptyMap()))
        }
        val viewModel = viewModel(cache = cache)
        viewModel.state.first { it.items.size == 2 }
        viewModel.toggleSelection("a")
        viewModel.toggleSelection("b")

        viewModel.addSelectedToLibrary()

        advanceUntilIdle()
        verify { val _ = any<Context>().stringResource(MR.strings.bulk_added_with_skipped, 1, 1) }
    }

    /** Grouped, the grid draws a1 a2 under one header and b1 b2 under the next, though the rank interleaves them. */
    @Test
    fun `range select in the grouped grid follows the order on screen`() = runTest {
        val first = RecommendationOrigin.Tracker("first")
        val second = RecommendationOrigin.Tracker("second")
        val cache = RelatedMangaCache().apply {
            val _ = put(
                MANGA_ID,
                RelatedPool(
                    listOf(
                        candidate("a1", origin = first),
                        candidate("b1", origin = second),
                        candidate("a2", origin = first),
                        candidate("b2", origin = second),
                    ),
                    emptyMap(),
                ),
            )
        }
        val viewModel = viewModel(cache = cache)
        viewModel.state.first { it.items.size == 4 }
        viewModel.toggleGrouping()

        viewModel.toggleSelection("a1")
        viewModel.toggleRangeSelection("a2")

        viewModel.state.value.selectedUrls shouldBe setOf("a1", "a2")
    }

    @Test
    fun `the bulk add's category picker follows the category sort order`() = runTest {
        library = FakeMangaLibrary(
            userCategories = listOf(Category(3L, "Zeta", 0L, 0L), Category(4L, "Alpha", 1L, 0L)),
            categorySortOrder = CategorySortOrder.A_TO_Z,
        )
        val cache = RelatedMangaCache().apply {
            val _ = put(MANGA_ID, RelatedPool(listOf(candidate("a", SOURCE_ID)), emptyMap()))
        }
        val viewModel = viewModel(cache = cache)
        viewModel.state.first { it.items.isNotEmpty() }
        viewModel.toggleSelection("a")

        viewModel.addSelectedToLibrary()

        val picker = viewModel.state.first { it.dialog != null }.dialog
        (picker as RelatedMangasBrowseViewModel.Dialog.ChangeCategory).initialSelection.map { it.value.id } shouldBe
            listOf(4L, 3L)
    }

    /**
     * Row 5 is a library member of a merged series filed under X; the related list offers its removed
     * source, which resolves to row 10. Answered from the table, as the merge manager reads it.
     */
    private fun returningMember(): RelatedMangasBrowseViewModel {
        lateinit var table: FakeMangaLibrary
        fun members() = listOf(5L, 10L).filter { table.rows[it]?.favorite == true }
        val mergeManager: MangaMergeManager = mockk(relaxed = true) {
            coEvery { groupLibraryMembers(any()) } answers { members() }
            coEvery { computeRelatedIds(any()) } answers {
                members().takeIf { firstArg<Long>() in it }?.toLongArray() ?: longArrayOf(firstArg())
            }
        }
        table = FakeMangaLibrary(
            userCategories = listOf(Category(X, "X", 0L, 0L), Category(Y, "Y", 1L, 0L)),
            defaultCategoryId = Y.toInt(),
            mergeManager = mergeManager,
        )
        library = table
        library.put(5L, favorite = true, categories = listOf(X))
        LibraryPreferences(store).defaultCategory.set(Y.toInt())
        return viewModel(
            cache = RelatedMangaCache().apply {
                val _ = put(MANGA_ID, RelatedPool(listOf(candidate("b", SOURCE_ID)), emptyMap()))
            },
        )
    }

    @Test
    fun `a related add of a source coming back to its merged series keeps the series in its categories`() = runTest {
        val viewModel = returningMember()
        viewModel.state.first { it.items.isNotEmpty() }
        viewModel.toggleSelection("b")

        viewModel.addSelectedToLibrary()
        viewModel.state.first { it.selectedUrls.isEmpty() }

        listOf(library.rows[10L]?.favorite, library.filed[10L], library.filed[5L]) shouldBe
            listOf(true, listOf(X), listOf(X))
    }

    /** The picker's confirm, which an add reaches when there is no usable default. */
    @Test
    fun `a related add confirmed in the picker keeps a returning source in its series' categories`() = runTest {
        val viewModel = returningMember()
        val row = library.insert(Manga.create().copy(id = 10L, url = "b", source = SOURCE_ID))

        viewModel.confirmCategories(listOf(row), listOf(Y), skipped = 0)
        advanceUntilIdle()
        verify { val _ = any<Context>().stringResource(MR.strings.bulk_added_to_library, 1) }

        listOf(library.filed[10L], library.filed[5L]) shouldBe listOf(listOf(X), listOf(X))
    }

    @Test
    fun `a column count changed while the grid is open reaches it`() = runTest {
        val viewModel = viewModel()

        LibraryPreferences(store).portraitColumns.set(4)

        viewModel.state.first { it.columns.portrait == 4 }.columns.portrait shouldBe 4
    }

    private companion object {
        const val MANGA_ID = 1L
        const val SOURCE_ID = 5L
        const val ANILIST_ID = 1L
        const val X = 3L
        const val Y = 4L
        const val LOCALIZE = "tachiyomi.core.common.i18n.LocalizeKt"
    }
}
