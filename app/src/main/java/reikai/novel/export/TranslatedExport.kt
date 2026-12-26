package reikai.novel.export

import reikai.translate.BookCredits
import reikai.translate.ExportedAs
import reikai.translate.GlossarySwap
import reikai.translate.NovelChapterTranslation
import reikai.translate.TranslationSegments
import reikai.translate.TranslationStatus
import reikai.translate.respellHtml

/**
 * A translated book's chapters as the reader shows them, from its own result for each
 * ([NovelChapterTranslation.Translation]): the name translated with the text, the originals by the reader's one rule
 * where [withOriginals], and the [credits] and the chapters not translated whole the book's marks and the finished
 * notice read.
 */
internal class TranslatedExport(private val withOriginals: Boolean) {
    val credits = BookCredits()

    var untranslated = 0
        private set

    var partly = 0
        private set

    /** Chapter [name] as [result] gives it, [stored] being its text as downloaded, for a book in [target]. */
    fun text(name: String, stored: String, result: NovelChapterTranslation.Translation, target: String): ExportText =
        when (val taken = ExportedAs.of(result.status, shown = result.isPartly)) {
            ExportedAs.TRANSLATION, ExportedAs.PARTLY -> {
                if (taken == ExportedAs.PARTLY) partly++
                when (val status = result.status) {
                    is TranslationStatus.Translated -> credits.credit(status.engine)
                    is TranslationStatus.Polished -> credits.credit(status.engine)
                    // Shown partly translated, as the reader shows it
                    else -> result.answeredBy?.let(credits::credit)
                }
                val shown = if (withOriginals) result.withOriginals() else result
                ExportText(shown.content.text, result.title ?: name)
            }
            // What was asked for already: the original, with the names the reader respells there
            ExportedAs.AS_WRITTEN -> ExportText(
                TranslationSegments.isSpaced(target).let { spaced ->
                    result.spellings.respellHtml(GlossarySwap.respellHtml(stored, result.names, spaced), spaced)
                },
                name,
            )
            ExportedAs.ORIGINAL -> {
                untranslated++
                // A name translated though no line is was paid for too
                result.title?.let { result.answeredBy?.let(credits::credit) }
                ExportText(stored, result.title ?: name)
            }
        }
}
