package reikai.presentation.reader

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import eu.kanade.tachiyomi.ui.reader.ReaderViewModel
import eu.kanade.tachiyomi.ui.reader.setting.ReaderBottomButton
import reikai.domain.entry.EntryId

/**
 * The dialogs the reader engine dispatches over one slot. One slot rather than one flag each, so a
 * loading dialog and a user-opened one stay mutually exclusive the way the host's single state
 * field made them.
 */
@Immutable
sealed interface ReaderDialog {

    /** Raised by the engine while a step, pick or reload loads [chapterId]. [webUrl] is its page on the
     *  source site, null until found or where it has none; a first open raises no dialog. */
    data class Loading(val chapterId: Long, val canWithdraw: Boolean = true, val webUrl: String? = null) : ReaderDialog

    /** A chapter that could not be loaded, offering another attempt, and its page on the source site
     *  where [webUrl] names one. Dismissed with nothing on screen, it closes the reader rather than
     *  leave a blank page with no retry left. */
    data class LoadFailed(
        val message: String?,
        val canKeepReading: Boolean,
        val webUrl: String? = null,
        val chapterId: Long? = null,
    ) : ReaderDialog

    data object Settings : ReaderDialog

    data object ReadingModeSelect : ReaderDialog

    /** A novel's reading-mode picker, over the capability that holds its own mode, which manga builds none of. */
    data class PageLayoutSelect(val settings: ReaderTextSettings) : ReaderDialog

    data object OrientationSelect : ReaderDialog

    data object ChapterList : ReaderDialog

    /**
     * Carries the capability the provider built for the long-pressed page rather than the page
     * itself, which is what keeps a manga type out of this vocabulary. It is also why the actions
     * take no argument: each instance is already bound to its page.
     */
    data class PageActions(val actions: ReaderPageActions) : ReaderDialog

    /** A picture in a novel chapter, full screen: [model] is what coil loads, [name] what Save calls it,
     *  [folder] where under Pictures it goes, [cover] the verb making it the cover of the novel it was opened in. */
    data class Picture(val model: Any, val name: String, val folder: String, val cover: ReaderPictureCover) :
        ReaderDialog

    /** Both carry the typography capability for the same reason: a type that builds none cannot
     *  raise them, so the buttons are absent rather than opening a picker over nothing. */
    data class TextSize(val settings: ReaderTextSettings) : ReaderDialog

    data class ThemeSelect(val settings: ReaderTextSettings) : ReaderDialog

    /** Arranging the session's own bottom bar, which [scope] names so neither reader edits the other's. */
    data class BottomButtons(val scope: ReaderBottomButton.Scope) : ReaderDialog

    /** The character sheet of [entry], the series whose chapter is open (a merged series' member). */
    data class CharacterSheet(val entry: EntryId) : ReaderDialog

    /** The originals of translated stretches, as their markup, which a long press or Show original on a selection
     *  asked for. */
    data class TranslationOriginal(val markups: List<String>) : ReaderDialog

    /** A passage the reader selected, translated from the language of [novelId] on request, the [chapter] it was
     *  selected from read for that language where nothing names one. */
    data class TranslatePassage(val text: String, val novelId: Long, val chapter: String?) : ReaderDialog

    /** Spell as: the selected [text] added as a spelling of one of [novelId]'s names. */
    data class SpellAs(val text: String, val novelId: Long) : ReaderDialog

    /** Carries the read-aloud capability, so a session without one cannot raise it. */
    data class SleepTimerSelect(val readAloud: ReaderReadAloud) : ReaderDialog
}

/**
 * Acting on one already-identified page. A content type with no page to act on never builds one, so
 * the dialog is unreachable for it rather than shown with dead buttons.
 */
@Stable
interface ReaderPageActions {
    fun save()

    fun share(copyToClipboard: Boolean)

    fun setAsCover()
}

/** Makes a picture, given its bytes, the cover of the entry it was opened in. */
fun interface ReaderPictureCover {
    suspend fun setAsCover(picture: suspend () -> ByteArray?): ReaderViewModel.SetAsCoverResult
}
