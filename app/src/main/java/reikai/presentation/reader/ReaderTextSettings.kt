package reikai.presentation.reader

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import reikai.domain.novel.NovelPageLayout
import reikai.domain.novel.NovelRenderingMode
import reikai.novel.translate.TranslationStatus

/** What the typography controls show while they are open. */
@Immutable
data class ReaderTextState(
    val fontSize: Int,
    val followSystemTheme: Boolean,
    /** The stored colours, which are what the picker marks as chosen. */
    val backgroundColor: String,
    val textColor: String,
)

/**
 * Typography, for a content type whose text the reader draws. Manga builds none: a page is an image
 * the source ships, so there is nothing for a font size or a page colour to act on, and that is what
 * makes these controls absent for manga rather than present and dead.
 */
@Stable
interface ReaderTextSettings {

    val state: Flow<ReaderTextState>

    fun setFontSize(size: Int)

    fun followSystemTheme()

    /** Both colours together, since a background without its text colour can be unreadable. */
    fun setThemeColors(background: String, textColor: String)

    /** The renderer this novel keeps for itself, null when it follows the rendering-mode setting. */
    val renderingMode: Flow<NovelRenderingMode?>

    fun setRenderingMode(mode: NovelRenderingMode?)

    /** The reading mode this novel keeps for itself, null when it follows the reading-mode setting. */
    val pageLayout: Flow<NovelPageLayout?>

    /** What the open novel reads in, its own mode or the setting, which the paged-only rows follow. */
    val effectivePageLayout: StateFlow<NovelPageLayout>

    fun setPageLayout(layout: NovelPageLayout?)

    /** Whether the open chapter was translated, which the translation line shows; never emits where none is. */
    val translation: Flow<TranslationStatus> get() = emptyFlow()

    /** Whether this novel is translated whatever the global switch says, null when it follows it. */
    val ownTranslation: Flow<Boolean?> get() = emptyFlow()

    fun setTranslation(on: Boolean?) = Unit

    /** Asks for the open chapter's translation again, after a failure or a stop. */
    fun retryTranslation() = Unit

    /** The language novels are translated into, blank for the device's; a global setting, not this novel's. */
    val targetLanguage: Flow<String> get() = emptyFlow()

    fun setTargetLanguage(code: String) = Unit
}
