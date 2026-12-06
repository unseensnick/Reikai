package reikai.novel.export

/** What text an exported book holds: the stored chapter, its translation, or each original with its translation. */
enum class EpubTextMode {
    ORIGINAL,
    TRANSLATED,
    BOTH,
}
