package reikai.novel.export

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
fun exportMayPay(billing: String?, asked: String?): Boolean = TranslationPlanning.covers(asked, billing)
