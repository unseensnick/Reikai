package reikai.novel.export

import reikai.translate.Payees
import reikai.translate.TranslationPlanning

/** What text an exported book holds: the stored chapter, its translation, or each original with its translation. */
enum class EpubTextMode {
    ORIGINAL,
    TRANSLATED,
    BOTH,
}

/**
 * Whether a translated export may send chapters to the engine: always when none bills, else only the [billing] engine
 * the user was [asked] about, so an engine switched to a paid one while the export waited in line never pays.
 */
fun exportMayPay(needed: Payees?, asked: Payees?): Boolean = TranslationPlanning.covers(asked, needed)

/**
 * The title a book exported as [this] is named by: one holding a translation says so ([translated] is the word),
 * so its file never passes for the original.
 */
fun EpubTextMode.bookTitle(title: String, translated: String): String =
    if (this == EpubTextMode.ORIGINAL) title else "$title ($translated)"
