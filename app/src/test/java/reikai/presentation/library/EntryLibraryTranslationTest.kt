package reikai.presentation.library

import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import reikai.domain.entry.EntryId
import reikai.domain.library.StoredType
import reikai.translate.TranslationActions

class EntryLibraryTranslationTest {

    @ParameterizedTest(name = "the delete {0}: failure reported {1}")
    @CsvSource("succeeds, false", "fails, true", "throws, true")
    fun `deleting translations reports a delete that failed or threw`(outcome: String, reported: Boolean) = runTest {
        val actions = mockk<TranslationActions> {
            coEvery { deleteAll(StoredType.MANGA, listOf(1L)) } answers {
                if (outcome == "throws") error("disk") else outcome == "succeeds"
            }
        }
        val translation = EntryLibraryTranslation(
            StoredType.MANGA,
            actions,
            CoroutineScope(StandardTestDispatcher(testScheduler)),
        ) { it }
        var failed = false

        translation.deleteTranslations(setOf(EntryId.Manga(1L))) { failed = true }
        advanceUntilIdle()

        failed shouldBe reported
    }
}
