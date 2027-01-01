package eu.kanade.presentation.more.settings.screen.advanced

import androidx.lifecycle.viewModelScope
import eu.kanade.tachiyomi.extension.ExtensionManager
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import reikai.domain.chapter.RecoveryPreferences
import reikai.domain.novel.LnSourceIdentity
import reikai.domain.novel.NovelHistoryRepository
import reikai.domain.novel.NovelPreferences
import reikai.domain.novel.NovelRepository
import reikai.domain.recovery.FakeRecoveryPurge
import reikai.novel.install.LnPluginInstaller
import reikai.novel.source.NovelSourceManager
import reikai.presentation.recents.EmittingPreferenceStore
import reikai.util.testAppScope
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.domain.source.interactor.GetSourcesWithNonLibraryManga
import tachiyomi.domain.source.model.Source
import tachiyomi.domain.source.model.SourceWithCount

class ClearDatabaseViewModelTest {
    private val recoveryPurge = FakeRecoveryPurge()
    private val recoveryPreferences = RecoveryPreferences(InMemoryPreferenceStore())

    /** The sources whose entries were deleted. */
    private val deleted = mutableListOf<String>()

    @BeforeEach
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @AfterEach
    fun tearDown() {
        Dispatchers.resetMain()
    }

    /** A manga stub keeps the name it was stored with, so an uninstalled novel source keeps its last seen one. */
    @Test
    fun `an uninstalled novel source is listed by the name it was last seen with`() = runTest {
        val model = ClearDatabaseViewModel(
            appScope = testAppScope(),
            recoveryPurge = recoveryPurge,
            recoveryPreferences = recoveryPreferences,
            mangaRepository = mockk(),
            historyRepository = mockk(),
            novelHistoryRepository = mockk(),
            getSourcesWithNonLibraryManga = mockk { every { subscribe() } returns flowOf(emptyList()) },
            novelRepository = mockk<NovelRepository> {
                every { getSourcesWithNonLibraryNovelAsFlow() } returns flowOf(listOf("p1" to 2L))
            },
            novelSourceManager = manager(seen = mapOf("p1" to LnSourceIdentity(name = "Old Site"))),
        )

        val ready = model.state.filterIsInstance<ClearDatabaseViewModel.State.Ready>().first()
        model.viewModelScope.cancel()

        ready.novelItems.single().name shouldBe "Old Site"
    }

    @Test
    fun `an uninstalled plugin keeps the icon it was last seen with`() = runTest {
        val model = ClearDatabaseViewModel(
            appScope = testAppScope(),
            recoveryPurge = recoveryPurge,
            recoveryPreferences = recoveryPreferences,
            mangaRepository = mockk(),
            historyRepository = mockk(),
            novelHistoryRepository = mockk(),
            getSourcesWithNonLibraryManga = mockk { every { subscribe() } returns flowOf(emptyList()) },
            novelRepository = mockk<NovelRepository> {
                every { getSourcesWithNonLibraryNovelAsFlow() } returns flowOf(listOf("p1" to 2L))
            },
            novelSourceManager = manager(
                seen = mapOf("p1" to LnSourceIdentity(name = "Old Site", iconUrl = "https://i/p1.png")),
            ),
        )

        val ready = model.state.filterIsInstance<ClearDatabaseViewModel.State.Ready>().first()
        model.viewModelScope.cancel()

        ready.novelItems.single().iconUrl shouldBe "https://i/p1.png"
    }

    /** Its remembered icon stays in the state; the row draws the missing-source icon over it, as for a manga stub. */
    @Test
    fun `an uninstalled plugin is marked not installed`() = runTest {
        val model = ClearDatabaseViewModel(
            appScope = testAppScope(),
            recoveryPurge = recoveryPurge,
            recoveryPreferences = recoveryPreferences,
            mangaRepository = mockk(),
            historyRepository = mockk(),
            novelHistoryRepository = mockk(),
            getSourcesWithNonLibraryManga = mockk { every { subscribe() } returns flowOf(emptyList()) },
            novelRepository = mockk<NovelRepository> {
                every { getSourcesWithNonLibraryNovelAsFlow() } returns flowOf(listOf("p1" to 2L))
            },
            novelSourceManager = manager(
                seen = mapOf("p1" to LnSourceIdentity(name = "Old Site", iconUrl = "https://i/p1.png")),
            ),
        )

        val ready = model.state.filterIsInstance<ClearDatabaseViewModel.State.Ready>().first()
        model.viewModelScope.cancel()

        ready.novelItems.single().isInstalled shouldBe false
    }

    @Test
    fun `an uninstalled plugin keeps the language it was last seen with`() = runTest {
        val model = ClearDatabaseViewModel(
            appScope = testAppScope(),
            recoveryPurge = recoveryPurge,
            recoveryPreferences = recoveryPreferences,
            mangaRepository = mockk(),
            historyRepository = mockk(),
            novelHistoryRepository = mockk(),
            getSourcesWithNonLibraryManga = mockk { every { subscribe() } returns flowOf(emptyList()) },
            novelRepository = mockk<NovelRepository> {
                every { getSourcesWithNonLibraryNovelAsFlow() } returns flowOf(listOf("p1" to 2L))
            },
            novelSourceManager = manager(seen = mapOf("p1" to LnSourceIdentity(name = "Old Site", lang = "ja"))),
        )

        val ready = model.state.filterIsInstance<ClearDatabaseViewModel.State.Ready>().first()
        model.viewModelScope.cancel()

        ready.novelItems.single().lang shouldBe "ja"
    }

    @Test
    fun `a tap on a manga source selects it`() = runTest {
        val source = Source(id = 1L, lang = "en", name = "Site", supportsLatest = false, isStub = false)
        val model = readyModel(manga = listOf(SourceWithCount(source, 2L)))

        model.toggleSelection(source)
        model.viewModelScope.cancel()

        (model.state.value as ClearDatabaseViewModel.State.Ready).selection shouldBe listOf(1L)
    }

    @Test
    fun `a tap on a novel source selects it`() = runTest {
        val model = readyModel(novels = listOf("p1" to 2L))

        model.toggleNovelSelection("p1")
        model.viewModelScope.cancel()

        (model.state.value as ClearDatabaseViewModel.State.Ready).novelSelection shouldBe listOf("p1")
    }

    @Test
    fun `a second tap on a manga source deselects it`() = runTest {
        val source = Source(id = 1L, lang = "en", name = "Site", supportsLatest = false, isStub = false)
        val model = readyModel(manga = listOf(SourceWithCount(source, 2L)))

        repeat(2) { model.toggleSelection(source) }
        model.viewModelScope.cancel()

        (model.state.value as ClearDatabaseViewModel.State.Ready).selection shouldBe emptyList()
    }

    @Test
    fun `a second tap on a novel source deselects it`() = runTest {
        val model = readyModel(novels = listOf("p1" to 2L))

        repeat(2) { model.toggleNovelSelection("p1") }
        model.viewModelScope.cancel()

        (model.state.value as ClearDatabaseViewModel.State.Ready).novelSelection shouldBe emptyList()
    }

    /** Clear database purges reset history for both types, whichever sources were picked. */
    @Test
    fun `a clear removes reset novel history`() = runTest {
        var novelResetsRemoved = 0
        val model = ClearDatabaseViewModel(
            appScope = testAppScope(),
            recoveryPurge = recoveryPurge,
            recoveryPreferences = recoveryPreferences,
            mangaRepository = mockk(),
            historyRepository = mockk(relaxed = true),
            novelHistoryRepository = mockk<NovelHistoryRepository> {
                coEvery { deleteResetNovelHistory() } answers { novelResetsRemoved += 1 }
            },
            getSourcesWithNonLibraryManga = mockk { every { subscribe() } returns flowOf(emptyList()) },
            novelRepository = mockk<NovelRepository> {
                every { getSourcesWithNonLibraryNovelAsFlow() } returns flowOf(emptyList())
            },
            novelSourceManager = manager(seen = emptyMap()),
        )
        model.state.filterIsInstance<ClearDatabaseViewModel.State.Ready>().first()

        model.removeMangaBySourceId(keepReadManga = false) shouldBe ClearDatabaseViewModel.ClearResult.Cleared
        model.viewModelScope.cancel()

        novelResetsRemoved shouldBe 1
    }

    @Test
    fun `a failed recovery purge keeps the selection for retry without touching either repository`() = runTest {
        val source = Source(id = 1L, lang = "en", name = "Site", supportsLatest = false, isStub = false)
        val model = readyModel(manga = listOf(SourceWithCount(source, 2L)), novels = listOf("p1" to 2L))
        model.toggleSelection(source)
        model.toggleNovelSelection("p1")
        recoveryPurge.blocked = true

        model.removeMangaBySourceId(keepReadManga = false) shouldBe ClearDatabaseViewModel.ClearResult.RecoveryBlocked

        (model.state.value as ClearDatabaseViewModel.State.Ready).novelSelection shouldBe listOf("p1")
        deleted shouldBe emptyList()
        model.viewModelScope.cancel()
    }

    @ParameterizedTest
    @CsvSource("true, 1", "false, p1")
    fun `a clear deletes the source picked and leaves the others`(manga: Boolean, picked: String) = runTest {
        val sources = listOf(1L, 2L).map {
            Source(id = it, lang = "en", name = "Site $it", supportsLatest = false, isStub = false)
        }
        val model = readyModel(
            manga = sources.map { SourceWithCount(it, 1L) },
            novels = listOf("p1" to 1L, "p2" to 1L),
        )
        if (manga) model.toggleSelection(sources.first()) else model.toggleNovelSelection("p1")

        val _ = model.removeMangaBySourceId(keepReadManga = false)
        model.viewModelScope.cancel()

        deleted shouldBe listOf(picked)
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `a clear reports entries kept in the selected source`(manga: Boolean) = runTest {
        val source = Source(id = 1L, lang = "en", name = "Site", supportsLatest = false, isStub = false)
        val model = readyModel(manga = listOf(SourceWithCount(source, 1L)), novels = listOf("p1" to 1L))
        if (manga) model.toggleSelection(source) else model.toggleNovelSelection("p1")

        model.removeMangaBySourceId(keepReadManga = false) shouldBe ClearDatabaseViewModel.ClearResult.KeptEntries
        model.viewModelScope.cancel()
    }

    private suspend fun readyModel(
        manga: List<SourceWithCount> = emptyList(),
        novels: List<Pair<String, Long>> = emptyList(),
    ) = ClearDatabaseViewModel(
        appScope = testAppScope(),
        recoveryPurge = recoveryPurge,
        recoveryPreferences = recoveryPreferences,
        mangaRepository = mockk(relaxUnitFun = true) {
            coEvery { deleteNonLibraryManga(any(), any()) } answers {
                deleted += firstArg<List<Long>>().map { it.toString() }
            }
        },
        historyRepository = mockk(relaxUnitFun = true),
        novelHistoryRepository = mockk(relaxUnitFun = true),
        getSourcesWithNonLibraryManga = mockk { every { subscribe() } returns flowOf(manga) },
        novelRepository = mockk<NovelRepository>(relaxUnitFun = true) {
            every { getSourcesWithNonLibraryNovelAsFlow() } returns flowOf(novels)
            coEvery { deleteNonLibraryNovels(any(), any()) } answers { deleted += firstArg<List<String>>() }
        },
        novelSourceManager = manager(seen = emptyMap()),
    ).also { model -> model.state.filterIsInstance<ClearDatabaseViewModel.State.Ready>().first() }

    private fun manager(seen: Map<String, LnSourceIdentity>) = NovelSourceManager(
        scope = testAppScope(),
        installer = { mockk<LnPluginInstaller>(relaxed = true) },
        extensionManager = mockk<ExtensionManager> {
            every { loadedNovelExtensionsFlow } returns
                MutableStateFlow(emptyList())
        },
        prefs = NovelPreferences(EmittingPreferenceStore()).apply { seenNovelSources().set(seen) },
    )
}
