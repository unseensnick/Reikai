package reikai.presentation.reader

import kotlinx.coroutines.flow.Flow
import reikai.domain.translate.ImproveEnglish
import reikai.novel.translate.TranslationProgress
import reikai.novel.translate.TranslationStatus

/**
 * The open series' translation, which the line under the top bar and the settings sheet show and change. Its own
 * capability rather than part of the typography, so a type translated without being text has it too.
 */
interface ReaderTranslation {
    /** Whether the open chapter was translated, which the translation line shows. */
    val status: Flow<TranslationStatus>

    /** How far [chapterId]'s translation has got while the reader waits on it, null when none is running. */
    fun progress(chapterId: Long): Flow<TranslationProgress?>

    /** Whether this series is translated whatever the global switch says, null when it follows it. */
    val own: Flow<Boolean?>

    fun setOwn(on: Boolean?)

    /** Asks for the open chapter's translation again, after a failure or a stop. */
    fun retry()

    /**
     * How far the visible chapter's translation has got while it is read, null when none is running: a manga's pages,
     * translated behind the ones shown. A novel's chapter waits for its own, shown by [progress] instead.
     */
    val pagesProgress: Flow<TranslationProgress?>

    /**
     * Whether each translated paragraph shows under its original; a global setting, not this series'. Null for a type
     * with no paragraphs to show twice, a manga page.
     */
    val bilingual: Flow<Boolean>?

    fun setBilingual(on: Boolean)

    /** The language translated into, blank for the device's; a global setting, not this series'. */
    val targetLanguage: Flow<String>

    fun setTargetLanguage(code: String)

    /** The chapter on screen's Improve English settings, null with none to show. */
    val improveEnglish: Flow<ImproveEnglish.Menu?>

    /** Improve English for the chapter on screen, its group or its series ([scope]); turning it on asks for it. */
    fun setImproveEnglish(scope: ImproveEnglish.Scope, on: Boolean?)
}
