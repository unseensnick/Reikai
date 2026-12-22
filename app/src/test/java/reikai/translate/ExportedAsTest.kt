package reikai.translate

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import reikai.translate.engine.TranslationResult.ErrorCode

/** What a translated export of either type puts in for a chapter, by how its translation stands. */
class ExportedAsTest {

    @ParameterizedTest(name = "{0}, shown {1}: {2}")
    @MethodSource("statuses")
    fun `a chapter is exported translated, as written or in its original`(
        status: TranslationStatus,
        shown: Boolean,
        expected: ExportedAs,
    ) {
        ExportedAs.of(status, shown) shouldBe expected
    }

    // Writing it in its original would replace an earlier export of it under the same name
    @Test
    fun `a stored translation that cannot be read fails the book`() {
        shouldThrow<UnreadableTranslation> { ExportedAs.of(TranslationPlanning.FOLDER_UNREADABLE) }
    }

    @Test
    fun `a book is marked machine-translated once an engine answered in it`() {
        val credits = BookCredits()
        val before = credits.mark

        credits.credit("Engine")

        (before to credits.mark) shouldBe (null to MACHINE_TRANSLATED_MARK)
    }

    companion object {
        @JvmStatic
        fun statuses() = listOf(
            Arguments.of(TranslationStatus.Translated("Engine", "ja", "en"), true, ExportedAs.TRANSLATION),
            Arguments.of(TranslationStatus.Polished("Engine"), true, ExportedAs.TRANSLATION),
            Arguments.of(TranslationStatus.AsWritten, false, ExportedAs.AS_WRITTEN),
            Arguments.of(TranslationStatus.NoText, false, ExportedAs.AS_WRITTEN),
            // Switched off before the export ran: never shipped as if it were translated, and the notice says so
            Arguments.of(TranslationStatus.Off, false, ExportedAs.ORIGINAL),
            // Shown partly translated with what is stored, as the reader shows it and the CBZ keeps its pages
            Arguments.of(TranslationStatus.Original(TranslationStatus.Reason.NOT_ASKED), true, ExportedAs.TRANSLATION),
            Arguments.of(TranslationStatus.Original(TranslationStatus.Reason.INCOMPLETE), true, ExportedAs.TRANSLATION),
            Arguments.of(TranslationStatus.Original(TranslationStatus.Reason.NOT_ASKED), false, ExportedAs.ORIGINAL),
            Arguments.of(
                TranslationStatus.Original(TranslationStatus.Reason.ENGINE_FAILED, ErrorCode.NETWORK_ERROR),
                false,
                ExportedAs.ORIGINAL,
            ),
        )
    }
}
