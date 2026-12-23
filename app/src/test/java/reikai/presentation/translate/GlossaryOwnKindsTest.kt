package reikai.presentation.translate

import androidx.lifecycle.viewModelScope
import io.kotest.matchers.shouldBe
import io.mockk.mockk
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import reikai.domain.db.PassThroughTransactions
import reikai.domain.entry.EntryId
import reikai.domain.library.StoredType
import reikai.domain.translate.EntryTranslationSettings
import reikai.domain.translate.FakeEntryTranslationSettings
import reikai.domain.translate.FakeEpochFiles
import reikai.domain.translate.FakeGlossaryRepository
import reikai.domain.translate.TranslationPreferences
import reikai.presentation.recents.EmittingPreferenceStore
import reikai.translate.SeriesTranslationSettings
import reikai.translate.page.RegionKind
import reikai.util.resetVirtualDispatchers
import reikai.util.virtualDispatchers

/** A series' translation page offers its own kinds of page text for manga, and hides the row for a novel. */
class GlossaryOwnKindsTest {

    @BeforeEach
    fun main() {
        val _ = virtualDispatchers()
    }

    private var model: GlossaryModel? = null

    @AfterEach
    fun resetMain() {
        model?.viewModelScope?.cancel()
        resetVirtualDispatchers()
    }

    @ParameterizedTest(name = "{0}: shown {1}")
    @CsvSource("MANGA, true", "NOVELS, false")
    fun `a manga series shows its own kinds beside the global ones, a novel no row`(type: StoredType, shown: Boolean) =
        runTest {
            val stored = FakeEntryTranslationSettings().apply {
                stored(type)[1] = EntryTranslationSettings(pageKinds = "SPEECH")
            }
            val preferences = TranslationPreferences(EmittingPreferenceStore())
            preferences.pageKinds().set(setOf("SPEECH", "SIGN"))
            val model = GlossaryModel(
                EntryId.of(type, 1),
                FakeGlossaryRepository(),
                mockk(relaxed = true),
                mockk(relaxed = true),
                preferences,
                mockk(relaxed = true),
                SeriesTranslationSettings(stored, FakeEpochFiles(), PassThroughTransactions),
                mockk(relaxed = true),
                this,
            ).also { model = it }

            advanceUntilIdle()

            model.ownKinds.value shouldBe
                OwnKinds(setOf(RegionKind.SPEECH), setOf(RegionKind.SPEECH, RegionKind.SIGN)).takeIf { shown }
        }
}
