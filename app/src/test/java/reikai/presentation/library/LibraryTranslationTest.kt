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

class LibraryTranslationTest {

    @ParameterizedTest(name = "the delete {0}: failure reported {1}")
    @CsvSource("succeeds, false", "fails, true", "throws, true")
    fun `deleting translations covers its own type's merged series, and reports one that failed or threw`(
        outcome: String,
        reported: Boolean,
    ) = runTest {
        val deleted = mutableListOf<Long>()
        val actions = mockk<TranslationActions> {
            coEvery { deleteAll(StoredType.MANGA, any()) } answers {
                deleted += secondArg<Collection<Long>>()
                if (outcome == "throws") error("disk") else outcome == "succeeds"
            }
        }
        val translation = LibraryTranslation(
            StoredType.MANGA,
            actions,
            CoroutineScope(StandardTestDispatcher(testScheduler)),
        ) { ids -> ids + 9L }
        var failed = false

        translation.deleteTranslations(setOf(EntryId.Manga(1L), EntryId.Novel(2L))) { failed = true }
        advanceUntilIdle()

        deleted shouldBe listOf(1L, 9L)
        failed shouldBe reported
    }
}
