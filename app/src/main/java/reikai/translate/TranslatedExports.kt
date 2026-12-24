package reikai.translate

import reikai.novel.export.EpubFileNames
import reikai.novel.export.EpubTextMode
import reikai.novel.export.bookTitle
import reikai.translate.engine.TranslationResult.ErrorCode
import java.io.IOException

/**
 * What marks an exported book of either type as machine-translated, in its metadata beside the engines credited, so a
 * reader app can tell (EU AI Act Art. 50(2)): an EPUB's package meta, a CBZ's ComicInfo notes.
 */
const val MACHINE_TRANSLATED_MARK = "reikai:machine-translated"

/** What a translated export puts in for one chapter, by the one rule a novel's EPUB and a manga's CBZ take. */
enum class ExportedAs {
    /** Translated or rewritten, its engines credited. */
    TRANSLATION,

    /** Translated or rewritten in part, as the reader shows it: credited as [TRANSLATION], and counted by the notice. */
    PARTLY,

    /** Already in the reading language, or nothing in it to translate: as written, which is what was asked for. */
    AS_WRITTEN,

    /** Switched off, or not translated for a reason the user can act on: its original, which the notice counts. */
    ORIGINAL,
    ;

    companion object {
        /**
         * [status] as an export takes it, [shown] for a chapter the reader shows answers in, as it shows one partly
         * translated (not asked further, left incomplete, or failed) with what it has. A translation that could not be
         * read throws, so the book fails and an earlier export under its name stays, rather than be replaced by originals.
         */
        fun of(status: TranslationStatus, shown: Boolean = false): ExportedAs = when (status) {
            is TranslationStatus.Translated, is TranslationStatus.Polished -> TRANSLATION
            TranslationStatus.AsWritten, TranslationStatus.NoText -> AS_WRITTEN
            TranslationStatus.Off -> ORIGINAL
            is TranslationStatus.Original -> when {
                status.error == ErrorCode.STORAGE_FAILED -> throw UnreadableTranslation()
                shown -> PARTLY
                else -> ORIGINAL
            }
        }
    }
}

/** The stored translation of a chapter could not be read, so its book is not written. */
class UnreadableTranslation : IOException("The stored translation could not be read")

/** One export run's books: the names they are written as, and the chapters not translated whole, for its notice. */
class ExportRun(private val translatedWord: String, extension: String) {
    private val names = EpubFileNames(extension)

    var leftOriginal = 0
        private set

    var partly = 0
        private set

    /** The file a book titled [title] holding [mode]'s text is written as, saying Translated where it holds one. */
    fun fileName(title: String, mode: EpubTextMode): String = names.next(mode.bookTitle(title, translatedWord))

    /** Counts a written book's chapters left in their [original], and those translated [partly]. */
    fun written(original: Int, partly: Int) {
        leftOriginal += original
        this.partly += partly
    }
}

/** One book's credits: every engine that answered in it, and the machine-translated mark once any did. */
class BookCredits {
    private val engines = LinkedHashSet<String>()

    val translators: List<String> get() = engines.toList()

    /** [MACHINE_TRANSLATED_MARK] for a book holding a translation, null for one that holds none. */
    val mark: String? get() = MACHINE_TRANSLATED_MARK.takeIf { engines.isNotEmpty() }

    /** Credits [answeredBy], engines joined as a status names them. */
    fun credit(answeredBy: String) {
        engines += creditedEngines(answeredBy)
    }
}
