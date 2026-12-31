package reikai.presentation.recents

import eu.kanade.tachiyomi.data.download.DownloadCache
import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.ui.history.HistoryViewModel
import eu.kanade.tachiyomi.ui.updates.UpdatesViewModel
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.extension.RegisterExtension
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import reikai.domain.category.RecentsSurface
import reikai.domain.library.ReikaiLibraryPreferences
import reikai.domain.novel.NovelRepository
import reikai.domain.novel.interactor.GetCustomNovelInfo
import reikai.domain.novel.interactor.GetNovelHistory
import reikai.domain.novel.interactor.RemoveNovelHistory
import reikai.domain.source.ReikaiSourcePreferences
import reikai.novel.download.NovelDownloadCache
import reikai.presentation.MainDispatcherExtension
import reikai.presentation.history.NovelHistoryViewModel
import reikai.presentation.updates.NovelUpdatesViewModel
import reikai.util.resetIoDispatcher
import reikai.util.testAppScope
import reikai.util.virtualDispatchers
import tachiyomi.domain.history.interactor.GetHistory
import tachiyomi.domain.history.interactor.RemoveHistory
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.manga.interactor.GetCustomMangaInfo
import tachiyomi.domain.updates.interactor.GetUpdates
import tachiyomi.domain.updates.service.UpdatesPreferences

/**
 * Every feed model reads the category selection of the surface that built it. The combined tab builds
 * the same four models the two separate tabs do, and while each read the selection of the tab it was
 * written for, a category excluded on the combined tab reached only its newly added lane. Each surface
 * here holds a different excluded category, so a model reading the wrong one names the wrong id.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RecentsFeedSurfaceTest {

    private val preferences = ReikaiSourcePreferences(EmittingPreferenceStore()).apply {
        updatesFilterCategories.set(true)
        updatesFilterCategoriesExclude.set(setOf("5"))
        historyFilterCategories.set(true)
        historyFilterCategoriesExclude.set(setOf("6"))
        recentsFilterCategories.set(true)
        recentsFilterCategoriesExclude.set(setOf("3"))
    }

    @JvmField
    @RegisterExtension
    val main = MainDispatcherExtension()

    // The query runs on IO, which this puts on the test scheduler beside Main.
    @BeforeEach
    fun setUp() {
        virtualDispatchers(UnconfinedTestDispatcher())
    }

    // Main stays set, so the extension can stop the models on it before it resets Main.
    @AfterEach
    fun tearDown() = resetIoDispatcher()

    @ParameterizedTest(name = "{0} on {1}")
    @MethodSource("feeds")
    fun `a feed model reads the category selection of the surface that built it`(
        feed: FeedProbe,
        surface: RecentsSurface,
        excluded: Long,
    ) = runTest {
        val asked = mutableListOf<List<Long>>()
        val state = feed.build(surface, preferences, main) { asked += it }
        // On the test scope, not its background one, so advanceUntilIdle runs the query before returning.
        val collector = launch { state.collect { } }
        advanceUntilIdle()
        collector.cancel()

        asked.first() shouldBe listOf(excluded)
    }

    companion object {
        @JvmStatic
        fun feeds(): List<Arguments> = listOf(
            Arguments.of(mangaUpdates, RecentsSurface.UPDATES, 5L),
            Arguments.of(mangaUpdates, RecentsSurface.RECENTS, 3L),
            Arguments.of(novelUpdates, RecentsSurface.UPDATES, 5L),
            Arguments.of(novelUpdates, RecentsSurface.RECENTS, 3L),
            Arguments.of(mangaHistory, RecentsSurface.HISTORY, 6L),
            Arguments.of(mangaHistory, RecentsSurface.RECENTS, 3L),
            Arguments.of(novelHistory, RecentsSurface.HISTORY, 6L),
            Arguments.of(novelHistory, RecentsSurface.RECENTS, 3L),
        )

        private val mangaUpdates = FeedProbe("manga updates") { surface, preferences, main, asked ->
            val downloadManager = mockk<DownloadManager> {
                every { statusFlow() } returns emptyFlow()
                every { progressFlow() } returns emptyFlow()
                every { queueState } returns MutableStateFlow(emptyList())
                every { getQueuedDownloadsByChapterId() } returns emptyMap()
            }
            val getUpdates = mockk<GetUpdates> {
                every { subscribe(any(), any(), any(), any(), any(), any(), any(), any()) } answers {
                    asked(arg(6))
                    flowOf(emptyList())
                }
            }
            val store = EmittingPreferenceStore()
            main.track(
                UpdatesViewModel(
                    surface = surface,
                    downloadManager = downloadManager,
                    downloadCache = mockk<DownloadCache> { every { changes } returns MutableStateFlow(Unit) },
                    getUpdates = getUpdates,
                    getCustomMangaInfo = mockk<GetCustomMangaInfo> {
                        every { subscribeAll() } returns
                            flowOf(emptyList())
                    },
                    libraryPreferences = LibraryPreferences(store),
                    updatesPreferences = UpdatesPreferences(store),
                    reikaiSourcePreferences = preferences,
                    reikaiLibraryPreferences = ReikaiLibraryPreferences(EmittingPreferenceStore()),
                ),
            ).state
        }

        private val novelUpdates = FeedProbe("novel updates") { surface, preferences, main, asked ->
            val repository = mockk<NovelRepository> {
                every { getFilteredNovelUpdatesAsFlow(any(), any(), any(), any(), any(), any(), any(), true) } answers
                    {
                        asked(arg(5))
                        flowOf(emptyList())
                    }
            }
            main.track(
                NovelUpdatesViewModel(
                    surface = surface,
                    novelRepo = repository,
                    downloadManagerProvider = { mockk { every { queueState } returns MutableStateFlow(emptyList()) } },
                    novelDownloadCache = mockk<NovelDownloadCache> { every { changes } returns MutableStateFlow(Unit) },
                    sourcePreferences = preferences,
                    updatesPreferences = UpdatesPreferences(EmittingPreferenceStore()).apply {
                        filterExcludedScanlators.set(true)
                    },
                    getCustomNovelInfo = mockk<GetCustomNovelInfo> {
                        every { subscribeAll() } returns
                            flowOf(emptyList())
                    },
                    reikaiLibraryPreferences = ReikaiLibraryPreferences(EmittingPreferenceStore()),
                ),
            ).state
        }

        private val mangaHistory = FeedProbe("manga history") { surface, preferences, main, asked ->
            val getHistory = mockk<GetHistory> {
                every { subscribe(any(), any(), any()) } answers {
                    asked(arg(2))
                    flowOf(emptyList())
                }
            }
            main.track(
                HistoryViewModel(
                    surface = surface,
                    getCustomMangaInfo = mockk<GetCustomMangaInfo> {
                        every { subscribeAll() } returns
                            flowOf(emptyList())
                    },
                    getHistory = getHistory,
                    removeHistory = mockk<RemoveHistory>(),
                    reikaiSourcePreferences = preferences,
                    appScope = testAppScope(),
                ),
            ).state
        }

        private val novelHistory = FeedProbe("novel history") { surface, preferences, main, asked ->
            val getNovelHistory = mockk<GetNovelHistory> {
                every { subscribe(any(), any(), any()) } answers {
                    asked(arg(2))
                    flowOf(emptyList())
                }
            }
            main.track(
                NovelHistoryViewModel(
                    surface = surface,
                    getNovelHistory = getNovelHistory,
                    getCustomNovelInfo = mockk<GetCustomNovelInfo> {
                        every { subscribeAll() } returns
                            flowOf(emptyList())
                    },
                    removeNovelHistory = mockk<RemoveNovelHistory>(),
                    sourcePreferences = preferences,
                    appScope = testAppScope(),
                ),
            ).state
        }
    }
}

/**
 * One feed model, built over a stubbed query that reports the excluded categories it was asked with.
 * [build] answers the model's state, which is what opens the query when collected.
 */
class FeedProbe(
    private val label: String,
    val build: (RecentsSurface, ReikaiSourcePreferences, MainDispatcherExtension, (List<Long>) -> Unit) -> Flow<*>,
) {
    override fun toString() = label
}
