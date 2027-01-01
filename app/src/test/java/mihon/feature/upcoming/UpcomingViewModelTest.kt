package mihon.feature.upcoming

import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.LocalDate
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.RegisterExtension
import reikai.domain.entry.EntryId
import reikai.domain.library.CategorySortOrder
import reikai.domain.library.FakeLibraryHiddenRepository
import reikai.domain.library.ReikaiLibraryPreferences
import reikai.presentation.MainDispatcherExtension
import reikai.presentation.recents.EmittingPreferenceStore
import tachiyomi.domain.category.model.Category
import tachiyomi.domain.manga.model.CustomMangaInfo
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.upcoming.service.UpcomingPreferences

class UpcomingViewModelTest {

    @JvmField
    @RegisterExtension
    val main = MainDispatcherExtension()

    private val store = EmittingPreferenceStore()

    @Test
    fun `the category filter lists categories in the category sort order`() = runTest {
        val preferences = ReikaiLibraryPreferences(store)
        preferences.categorySortOrder.set(CategorySortOrder.A_TO_Z)
        val viewModel = main.track(
            UpcomingViewModel(
                getUpcomingManga = mockk(relaxed = true),
                getCategories = mockk {
                    every { subscribe() } returns
                        flowOf(listOf(Category(3L, "Zeta", 0L, 0L), Category(4L, "Alpha", 1L, 0L)))
                },
                upcomingPreferences = UpcomingPreferences(store),
                reikaiLibraryPreferences = preferences,
                libraryHidden = FakeLibraryHiddenRepository(),
                mangaMergeManager = mockk(relaxed = true),
                getEntryCustomInfo = mockk(relaxed = true),
            ),
        )

        viewModel.categories.first().map { it.name } shouldBe listOf("Alpha", "Zeta")
    }

    /** Series 1 and 2 are one merged series, 3 and 4 another with 4 hidden, 5 is hidden alone, 6 has an edited title. */
    @Test
    fun `series show as the library shows them`() = runTest {
        val upcoming = (1L..6L).map {
            Manga.create().copy(id = it, title = "Series $it", nextUpdate = LocalDate(2027, 1, it.toInt()))
        }
        val memberships = mapOf(1L to 10L, 2L to 10L, 3L to 20L, 4L to 20L)
        val viewModel = main.track(
            UpcomingViewModel(
                getUpcomingManga = mockk { coEvery { subscribe(any(), any()) } returns flowOf(upcoming) },
                getCategories = mockk(relaxed = true),
                upcomingPreferences = UpcomingPreferences(store),
                reikaiLibraryPreferences = ReikaiLibraryPreferences(store),
                libraryHidden = FakeLibraryHiddenRepository(setOf(EntryId.Manga(4L), EntryId.Manga(5L))),
                mangaMergeManager = mockk {
                    every { membershipChanges() } returns flowOf(memberships)
                    coEvery { groupIdsFor(any()) } returns memberships
                },
                getEntryCustomInfo = mockk {
                    every { subscribeAll() } returns
                        flowOf(mapOf(EntryId.Manga(6L) to CustomMangaInfo(mangaId = 6L, title = "Edited")))
                },
            ),
        )

        val shown = viewModel.state.first { it.items.isNotEmpty() }

        shown.items.filterIsInstance<UpcomingUIModel.Item>().map { it.manga.title } shouldBe
            listOf("Series 1", "Edited")
        shown.events.values.sum() shouldBe 2
    }
}
