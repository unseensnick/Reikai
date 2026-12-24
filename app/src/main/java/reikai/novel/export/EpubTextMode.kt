package reikai.novel.export

/** What text an exported book holds: the stored chapter, its translation, or each original with its translation. */
enum class EpubTextMode {
    ORIGINAL,
    TRANSLATED,
    BOTH,
}

/**
 * The title a book exported as [this] is named by: one holding a translation says so ([translated] is the word),
 * so its file never passes for the original.
 */
fun EpubTextMode.bookTitle(title: String, translated: String): String =
    if (this == EpubTextMode.ORIGINAL) title else "$title ($translated)"
