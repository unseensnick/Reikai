package reikai.presentation.reader

import kotlinx.coroutines.flow.Flow
import reikai.domain.translate.ImproveEnglish
import reikai.translate.Billing
import reikai.translate.TranslationProgress
import reikai.translate.TranslationStatus

/**
 * The open series' translation, which the line under the top bar and the settings sheet show and change. Its own
 * capability rather than part of the typography, so a type translated without being text has it too.
 */
interface ReaderTranslation {
    /** Whether translation is switched on, followed live, since the switch can come on with the reader open. */
    val isOn: Flow<Boolean>

    /** Whether the open chapter was translated, which the translation line shows. */
    val status: Flow<TranslationStatus>

    /** How far [chapterId]'s translation has got, null when none is running, shown as [progressMode] says. */
    fun progress(chapterId: Long): Flow<TranslationProgress?>

    val progressMode: ProgressMode

    /** Whether this series is translated whatever the global switch says, null when it follows it. */
    val own: Flow<Boolean?>

    fun setOwn(on: Boolean?)

    /** Asks for the open chapter's translation again, after a failure or a stop. */
    fun retry()

    /**
     * What a Translate on the open chapter is asked about before it pays, null where it pays nothing: an engine that
     * costs nothing, or a chapter translated whole whose series is only [switchedOn] again.
     */
    suspend fun ask(switchedOn: Boolean): TranslateAsk?

    /**
     * Translates the chapter [ask] was opened for, whichever is on screen by now, and [more] of its series after it as
     * each is reached. [onCountLost] is told on the main thread where only that chapter could be agreed to.
     */
    fun translate(ask: TranslateAsk, more: Int, onCountLost: () -> Unit)

    /** How many more chapters of the series a tap counts for, zero for none. */
    val chaptersLeft: Flow<Int>

    /** Has a tap count for no more chapters to come. */
    fun stopChaptersLeft()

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

/**
 * A Translate on [chapterId] waiting for a yes to what it pays ([billing]), kept as it was opened: the engines and the
 * chapter on screen can both change meanwhile. Its series is [switchedOn] with the yes, where it shows its original.
 */
data class TranslateAsk(val chapterId: Long, val billing: Billing, val switchedOn: Boolean)

/** The ask on [chapterId] ([ReaderTranslation.ask]), one rule for both types. */
internal suspend fun translateAsk(
    chapterId: Long,
    billing: Billing?,
    switchedOn: Boolean,
    isFinished: suspend () -> Boolean,
): TranslateAsk? = billing?.takeUnless { switchedOn && isFinished() }?.let { TranslateAsk(chapterId, it, switchedOn) }

/** How a type's translation progress is shown. */
enum class ProgressMode {
    /** The chapter opens once translated, so its loading spinner counts it: a novel's text. */
    BLOCKING,

    /** The chapter opens at once and is translated behind the pages shown, counted on a strip: a manga's pages. */
    PROGRESSIVE,
}
