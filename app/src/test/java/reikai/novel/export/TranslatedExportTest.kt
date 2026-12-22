package reikai.novel.export

import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import reikai.novel.content.NovelChapterContent
import reikai.translate.NovelChapterTranslation.Translation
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
    @ParameterizedTest(name = "{0}: originals {1}")
    @MethodSource("originalsShown")
    fun `a book of both shows the originals only beside a translation`(status: TranslationStatus, shown: Boolean) {
        val html = TranslatedExport(withOriginals = true).text("c", "<p>stored</p>", result(status), "en").html

        if (shown) html shouldContain "こんにちは" else html shouldNotContain "こんにちは"
    }

    // Translation switched off after the export was asked for is a chapter left in its original, which the notice
    // counts ([reikai.translate.ExportedAsTest] holds the rule)
    @Test
    fun `a chapter switched off is written in its original and counted for the notice`() {
        val export = TranslatedExport(withOriginals = false)

        val text = export.text("c", "<p>stored</p>", result(TranslationStatus.Off), "en")

        (text.html to export.untranslated) shouldBe ("<p>stored</p>" to 1)
    }

    // The reader shows what is stored of a chapter not asked further, as the CBZ keeps its translated pages
    @Test
    fun `a chapter shown partly translated is written as shown and credited`() {
        val export = TranslatedExport(withOriginals = false)
        val partly = result(TranslationStatus.Original(TranslationStatus.Reason.NOT_ASKED)).copy(answeredBy = "Engine")

        val text = export.text("c", "<p>stored</p>", partly, "en")

        (text.html to export.untranslated to export.credits.translators) shouldBe
            (translated.text to 0 to listOf("Engine"))
    }

    companion object {
        @JvmStatic
        fun originalsShown() = listOf(
            Arguments.of(TranslationStatus.Translated("Engine", "ja", "en"), true),
            Arguments.of(TranslationStatus.Polished("Engine"), false),
        )
    }
}
