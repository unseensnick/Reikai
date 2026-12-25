package reikai.presentation.library

import dev.icerock.moko.resources.StringResource
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.EnumSource
import reikai.domain.entry.EntryId
import reikai.domain.library.StoredType
import reikai.translate.Billing
import reikai.translate.Deletion
import reikai.translate.Payees
import reikai.translate.PickedChapter
import reikai.translate.Split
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

    // Not whether each is translated already, a read per series over a selection as wide as the library
    @Test
    fun `Translate over a selection counts its chapters and names what bills without reading each series`() = runTest {
        val on = PickedChapter(1, 1, 0, "1", "/1")
        val off = PickedChapter(2, 1, 1, "2", "/2")
        val paid = Billing("Claude", Payees("Claude"))
        val actions = mockk<TranslationActions> {
            coEvery { chapters(any(), any()) } returns Split(listOf(on), listOf(off))
            every { billing(StoredType.MANGA) } returns paid
        }

        LibraryTranslation(StoredType.MANGA, actions, this) { it }.offered(setOf(EntryId.Manga(1L))) shouldBe
            (TranslateCounts(1, 1) to paid)
    }

    @ParameterizedTest(name = "{0}, all {1}")
    @CsvSource("MANGA, false", "MANGA, true", "NOVELS, false", "NOVELS, true")
    fun `Translate queues its own type's chapters, all or the downloaded, agreed to what the dialog named`(
        type: StoredType,
        all: Boolean,
    ) = runTest {
        val on = PickedChapter(1, 1, 0, "1", "/1")
        val off = PickedChapter(2, 1, 1, "2", "/2")
        val asked = mutableListOf<List<Any?>>()
        val actions = mockk<TranslationActions> {
            coEvery { chapters(type, listOf(1L)) } returns Split(listOf(on), listOf(off))
            coEvery { translate(any(), any(), any(), any(), any()) } answers {
                asked += listOf(firstArg(), secondArg(), thirdArg(), arg<Any?>(3))
                secondArg<List<PickedChapter>>().size
            }
        }
        val translation = LibraryTranslation(type, actions, this) { ids -> ids + 9L }
        val other = StoredType.entries.first { it != type }
        val queued = mutableListOf<Int?>()

        translation.translate(setOf(EntryId.of(type, 1L), EntryId.of(other, 2L)), all, Payees("Claude")) {
            queued += it
        }
        advanceUntilIdle()

        // Every member of the merged series, since they share the switch this turns on
        asked shouldBe
            listOf(listOf(type, if (all) listOf(on, off) else listOf(on), listOf(1L, 9L), Payees("Claude").joined))
        queued shouldBe listOf(if (all) 2 else 1)
    }

    // Neither may be left unsaid, nor thrown at the app scope, which crashes a debug build
    @Test
    fun `a Translate or a delete that throws is reported as failed`() = runTest {
        val actions = mockk<TranslationActions> {
            coEvery { chapters(any(), any()) } throws IllegalStateException("disk")
            coEvery { deleteAll(any(), any()) } throws IllegalStateException("disk")
        }
        val uncaught = mutableListOf<Throwable>()
        val appScope = CoroutineScope(
            SupervisorJob() + StandardTestDispatcher(testScheduler) +
                CoroutineExceptionHandler { _, e -> uncaught += e },
        )
        val translation = LibraryTranslation(StoredType.MANGA, actions, appScope) { it }
        val queued = mutableListOf<Int?>()
        val said = mutableListOf<StringResource>()

        translation.translate(setOf(EntryId.Manga(1L)), all = false, agreed = null) { queued += it }
        translation.deleteTranslations(setOf(EntryId.Manga(1L))) { said += it }
        advanceUntilIdle()

        (queued to said) shouldBe (listOf(null) to listOf(MR.strings.translation_delete_failed))
        uncaught shouldBe emptyList()
    }
}
