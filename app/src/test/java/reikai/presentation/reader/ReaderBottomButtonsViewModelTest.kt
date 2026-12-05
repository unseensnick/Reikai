package reikai.presentation.reader

import eu.kanade.tachiyomi.ui.reader.setting.ReaderBottomButton
import eu.kanade.tachiyomi.ui.reader.setting.ReaderBottomButton.Rotation
import eu.kanade.tachiyomi.ui.reader.setting.ReaderBottomButton.Scope
import eu.kanade.tachiyomi.ui.reader.setting.ReaderBottomButton.TextSize
import eu.kanade.tachiyomi.ui.reader.setting.ReaderBottomButton.ViewChapters
import eu.kanade.tachiyomi.ui.reader.setting.ReaderPreferences
import io.kotest.matchers.shouldBe
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import reikai.domain.novel.NovelPreferences
import reikai.presentation.recents.EmittingPreferenceStore

class ReaderBottomButtonsViewModelTest {

    private val store = EmittingPreferenceStore()
    private val readerPreferences = ReaderPreferences(store)
    private val novelPreferences = NovelPreferences(store)

    @BeforeEach
    fun setUp() {
        Dispatchers.setMain(StandardTestDispatcher())
    }

    @AfterEach
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun viewModel(scope: Scope) = ReaderBottomButtonsViewModel(scope, readerPreferences, novelPreferences)

    /** What that scope's reader draws, read off its own provider, which is what the editor has to reach. */
    private suspend fun drawn(scope: Scope): List<ReaderBottomButton> = when (scope) {
        Scope.Manga -> MangaReaderProvider(
            viewModel = mockk(relaxed = true),
            readerPreferences = readerPreferences,
            downloadManager = mockk(relaxed = true),
            titleWords = EnglishChapterTitleWords,
        )
        else -> NovelReaderProvider(
            viewModel = mockk(relaxed = true),
            novelPreferences = novelPreferences,
            fontManager = mockk(),
            imageRequests = mockk(),
            titleWords = EnglishChapterTitleWords,
            translationPreferences = mockk(),
        )
    }.bottomButtons.first()

    @ParameterizedTest
    @EnumSource(value = Scope::class, names = ["Manga", "Novel"])
    fun `moving a button changes the order the reader draws`(scope: Scope) = runTest {
        val viewModel = viewModel(scope)
        val moved = listOf(Rotation, ViewChapters) + (ReaderBottomButton.offeredIn(scope) - Rotation - ViewChapters)

        viewModel.move(moved)

        drawn(scope).take(2) shouldBe listOf(Rotation, ViewChapters)
    }

    @ParameterizedTest
    @EnumSource(value = Scope::class, names = ["Manga", "Novel"])
    fun `turning a button off removes it from the bar`(scope: Scope) = runTest {
        val viewModel = viewModel(scope)

        viewModel.toggle(ViewChapters)

        drawn(scope).contains(ViewChapters) shouldBe false
    }

    @ParameterizedTest
    @EnumSource(value = Scope::class, names = ["Manga", "Novel"])
    fun `turning a button on adds it to the bar`(scope: Scope) = runTest {
        val viewModel = viewModel(scope)

        viewModel.toggle(ReaderBottomButton.Share)

        drawn(scope).contains(ReaderBottomButton.Share) shouldBe true
    }

    @Test
    fun `a button turned off keeps its place in the editor`() = runTest {
        val viewModel = viewModel(Scope.Novel)
        viewModel.move(listOf(TextSize) + (ReaderBottomButton.offeredIn(Scope.Novel) - TextSize))

        viewModel.toggle(TextSize)

        viewModel.rows().first() shouldBe ReaderBottomButtonsViewModel.Row(TextSize, enabled = false)
    }

    @ParameterizedTest
    @EnumSource(value = Scope::class, names = ["Manga", "Novel"])
    fun `the editor shows the gear as on though nothing selects it`(scope: Scope) = runTest {
        viewModel(scope).rows().single { it.button == ReaderBottomButton.Settings }.enabled shouldBe true
    }

    private fun filled(scope: Scope) =
        ReaderBottomButton.BarPreferences.of(scope, readerPreferences, novelPreferences).filled.get()

    @ParameterizedTest
    @EnumSource(value = Scope::class, names = ["Manga", "Novel"])
    fun `the fill switch turns its reader's fill on`(scope: Scope) = runTest {
        viewModel(scope).setFilled(true)

        filled(scope) shouldBe true
    }

    @ParameterizedTest
    @EnumSource(value = Scope::class, names = ["Manga", "Novel"])
    fun `the fill switch leaves the other reader's fill alone`(scope: Scope) = runTest {
        viewModel(scope).setFilled(true)

        filled(if (scope == Scope.Manga) Scope.Novel else Scope.Manga) shouldBe false
    }
}
