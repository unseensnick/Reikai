package reikai.translate

import android.content.Context
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.MethodSource
import reikai.data.export.ExportWork
import reikai.translate.engine.TranslationResult.ErrorCode
import tachiyomi.core.common.i18n.pluralStringResource
import tachiyomi.i18n.MR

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

    // Counted with the originals it would read as one, and uncounted as a chapter translated whole
    @ParameterizedTest(name = "{0} in the original, {1} partly: \"{2}\"")
    @CsvSource(
        nullValues = ["null"],
        value = ["0, 0, null", "1, 0, 1 original", "0, 2, 2 partly", "1, 2, 1 original/2 partly"],
    )
    fun `the finished notice counts chapters partly translated apart from originals`(
        original: Int,
        partly: Int,
        says: String?,
    ) {
        mockkStatic("tachiyomi.core.common.i18n.LocalizeKt")
        every { any<Context>().pluralStringResource(MR.plurals.export_epub_untranslated, any(), any()) } answers
            { "${thirdArg<Int>()} original" }
        every { any<Context>().pluralStringResource(MR.plurals.export_partly_translated, any(), any()) } answers
            { "${thirdArg<Int>()} partly" }
        val run = ExportRun("Translated", "epub").apply { written(original, partly) }

        ExportWork.untranslatedLine(mockk(), run)?.replace("\n", "/") shouldBe says
        unmockkStatic("tachiyomi.core.common.i18n.LocalizeKt")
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
            Arguments.of(TranslationStatus.Original(TranslationStatus.Reason.NOT_ASKED), true, ExportedAs.PARTLY),
            Arguments.of(TranslationStatus.Original(TranslationStatus.Reason.INCOMPLETE), true, ExportedAs.PARTLY),
            Arguments.of(
                TranslationStatus.Original(TranslationStatus.Reason.ENGINE_FAILED, ErrorCode.NETWORK_ERROR),
                true,
                ExportedAs.PARTLY,
            ),
            Arguments.of(TranslationStatus.Original(TranslationStatus.Reason.NOT_ASKED), false, ExportedAs.ORIGINAL),
            Arguments.of(
                TranslationStatus.Original(TranslationStatus.Reason.ENGINE_FAILED, ErrorCode.NETWORK_ERROR),
                false,
                ExportedAs.ORIGINAL,
            ),
        )
    }
}
