package reikai.presentation.library

import dev.icerock.moko.resources.StringResource
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import reikai.domain.entry.EntryId
import reikai.domain.library.StoredType
import reikai.translate.Deletion
import reikai.translate.TranslationActions
import tachiyomi.i18n.MR

class LibraryTranslationTest {

    @ParameterizedTest(name = "{0}")
    @EnumSource(Deletion::class)
    fun `deleting translations covers its own type's merged series, and says why any stayed`(
        deletion: Deletion,
    ) = runTest {
        val deleted = mutableListOf<Long>()
        val actions = mockk<TranslationActions> {
            coEvery { deleteAll(StoredType.MANGA, any()) } answers {
                deleted += secondArg<Collection<Long>>()
                deletion
            }
        }
        val translation = LibraryTranslation(
            StoredType.MANGA,
            actions,
            CoroutineScope(StandardTestDispatcher(testScheduler)),
        ) { ids -> ids + 9L }
        val said = mutableListOf<StringResource>()

        translation.deleteTranslations(setOf(EntryId.Manga(1L), EntryId.Novel(2L))) { said += it }
        advanceUntilIdle()

        deleted shouldBe listOf(1L, 9L)
        said shouldBe when (deletion) {
            Deletion.WHOLE -> emptyList()
            Deletion.PARTLY -> listOf(MR.strings.translation_delete_failed)
            Deletion.NOT_SAVED -> listOf(MR.strings.translation_delete_not_saved)
        }
    }
}
