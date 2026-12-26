package reikai.novel.export

import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.MethodSource
import reikai.domain.novel.model.NovelChapter
import reikai.domain.translate.GlossaryTerm
import reikai.domain.translate.NameSpellings
import reikai.novel.content.NovelChapterContent
import reikai.presentation.reader.StoredNovelTranslation
import reikai.translate.Consent
import reikai.translate.CountedStorage
import reikai.translate.NovelChapterTranslation.Translation
import reikai.translate.TapAsk
import reikai.translate.TranslationStatus

/** What a translated EPUB export writes for a chapter, from the reader's own result for it. */
class TranslatedExportTest {

    private val translated = NovelChapterContent("<p><span data-rk-src=\"0\">Hello</span></p>", isPlainText = false)

    private fun result(status: TranslationStatus, title: String? = null) =
        Translation(translated, status, originals = listOf("こんにちは"), title = title)

    @Test
    fun `a translated chapter is titled by the name translated with it`() {
        val text = TranslatedExport(withOriginals = false)
            .text(
                "第一話",
                "<p>stored</p>",
                result(TranslationStatus.Translated("Engine", "ja", "en"), "Chapter One"),
                "en",
            )

        text.title shouldBe "Chapter One"
    }

    // A rewrite is in the language it was written in, so the reader's bilingual view shows it alone
    @ParameterizedTest(name = "{0}, a rewrite {1}: originals {2}")
    @MethodSource("originalsShown")
    fun `a book of both shows the originals only beside a translation`(
        status: TranslationStatus,
        isRewrite: Boolean,
        shown: Boolean,
    ) {
        val result = result(status).copy(answeredBy = "Engine", isRewrite = isRewrite)

        val html = TranslatedExport(withOriginals = true).text("c", "<p>stored</p>", result, "en").html

        if (shown) html shouldContain "こんにちは" else html shouldNotContain "こんにちは"
    }

    @Test
    fun `a chapter with none of it translated shows no originals beside itself`() {
        val result = result(TranslationStatus.Original(TranslationStatus.Reason.ENGINE_FAILED))

        result.withOriginals() shouldBe result
    }

    // Its name was kept from its list, and no line of it reads translated
    @Test
    fun `a chapter with only its name translated keeps it, its engine credited`() {
        val export = TranslatedExport(withOriginals = false)
        val result = result(TranslationStatus.Original(TranslationStatus.Reason.INCOMPLETE), "Chapter One")

        val text = export.text("第一話", "<p>stored</p>", result.copy(answeredBy = "Engine"), "en")

        (text.html to text.title) shouldBe ("<p>stored</p>" to "Chapter One")
        (export.credits.translators to export.untranslated) shouldBe (listOf("Engine") to 1)
    }

    // Translation switched off after the export was asked for is a chapter left in its original, which the notice
    // counts ([reikai.translate.ExportedAsTest] holds the rule)
    @Test
    fun `a chapter switched off is written in its original and counted for the notice`() {
        val export = TranslatedExport(withOriginals = false)

        val text = export.text("c", "<p>stored</p>", result(TranslationStatus.Off), "en")

        (text.html to export.untranslated) shouldBe ("<p>stored</p>" to 1)
    }

    // One tap pays for every book, so the first answer the full phone cannot keep is the last one paid for
    @ParameterizedTest(name = "phone full {0}: {1} requests for the two novels left")
    @CsvSource("true, 1", "false, 6")
    fun `an export pays for nothing more once an answer could be kept nowhere`(full: Boolean, requests: Int) = runTest {
        val counted = CountedStorage()
        val translation = StoredNovelTranslation(this, counted, charges = true)
        val content = NovelChapterContent("<p>가</p>", isPlainText = false)
        fun chapterOf(novel: Long) = mockk<NovelChapter> { every { id } returns novel }
        suspend fun export(novels: List<Long>, ask: TapAsk?) = novels.map {
            translation.translate(chapterOf(it), content, Consent.ofExport(ask, translation.payees)) { true }.status
        }
        export(listOf(3), TapAsk(translation.payees!!))
        translation.engine.requests = 0
        counted.full = full

        val statuses = export(listOf(1, 2, 3), TapAsk(translation.payees!!))

        translation.engine.requests shouldBe requests
        statuses.map { it is TranslationStatus.Translated } shouldBe listOf(!full, !full, true)
    }

    // The reader shows what is stored of a chapter not asked further, as the CBZ keeps its translated pages
    @Test
    fun `a chapter shown partly translated is written as shown, credited and counted as partly translated`() {
        val export = TranslatedExport(withOriginals = false)
        val partly = result(partly(TranslationStatus.Reason.NOT_ASKED)).copy(answeredBy = "Engine")

        val text = export.text("c", "<p>stored</p>", partly, "en")

        (text.html to export.credits.translators) shouldBe (translated.text to listOf("Engine"))
        (export.untranslated to export.partly) shouldBe (0 to 1)
    }

    @Test
    fun `translated lines nobody is known to have given are written all the same`() {
        val export = TranslatedExport(withOriginals = false)

        val text = export.text("c", "<p>stored</p>", result(partly(TranslationStatus.Reason.NOT_ASKED)), "en")

        (text.html to export.credits.translators) shouldBe (translated.text to emptyList())
    }

    @Test
    fun `a chapter exported as written spells names as the reader does, the user's own first`() {
        val result = result(TranslationStatus.AsWritten).copy(
            names = listOf(GlossaryTerm("Rion", "Leon")),
            spellings = NameSpellings(mapOf("Leon" to "Reon")),
        )

        TranslatedExport(withOriginals = false).text("c", "<p>Rion</p>", result, "en").html shouldBe "<p>Reon</p>"
    }

    companion object {
        private fun partly(reason: TranslationStatus.Reason) = TranslationStatus.Original(reason, partly = true)

        @JvmStatic
        fun originalsShown() = listOf(
            Arguments.of(TranslationStatus.Translated("Engine", "ja", "en"), false, true),
            Arguments.of(TranslationStatus.Polished("Engine"), true, false),
            Arguments.of(partly(TranslationStatus.Reason.ENGINE_FAILED), false, true),
            Arguments.of(partly(TranslationStatus.Reason.ENGINE_FAILED), true, false),
        )
    }
}
