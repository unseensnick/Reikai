package reikai.presentation.reader.text

import android.app.SearchManager
import android.content.ActivityNotFoundException
import android.content.Intent
import android.text.Spanned
import android.view.ActionMode
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.widget.TextView
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.i18n.MR

/**
 * Adds Translate, Spell as, Show original and Web search to a chapter text's selection menu, as the WebView mode's
 * menu has them. Web search is offered only when an app answers one, so it never does nothing; Translate only with
 * [onTranslate] and Spell as only with [onSpell], each while [translationOn] answers true as the menu opens; and Show
 * original only while the selection holds a translated stretch of the chapter [chapterOf] names.
 */
internal class ChapterTextSelection(
    private val view: TextView,
    private val onTranslate: ((String) -> Unit)?,
    private val onSpell: ((String) -> Unit)? = null,
    private val onOriginal: ((chapterId: Long, indices: List<Int>) -> Unit)? = null,
    private val translationOn: () -> Boolean = { true },
    private val chapterOf: (TextView) -> Long? = { null },
) : ActionMode.Callback {

    override fun onCreateActionMode(mode: ActionMode, menu: Menu): Boolean {
        if (onTranslate != null && translationOn()) {
            val title = view.context.stringResource(MR.strings.translation_translate)
            menu.add(Menu.NONE, TRANSLATE, Menu.CATEGORY_SECONDARY, title)
        }
        if (onSpell != null && translationOn()) {
            menu.add(Menu.NONE, SPELL, Menu.CATEGORY_SECONDARY, view.context.stringResource(MR.strings.spell_as))
        }
        if (onOriginal != null) {
            val title = view.context.stringResource(MR.strings.translation_show_original)
            menu.add(Menu.NONE, ORIGINAL, Menu.CATEGORY_SECONDARY, title).isVisible = selectedOriginals().isNotEmpty()
        }
        if (webSearch("").resolveActivity(view.context.packageManager) != null) {
            val title = view.context.stringResource(MR.strings.action_web_search)
            menu.add(Menu.NONE, WEB_SEARCH, Menu.CATEGORY_SECONDARY, title)
        }
        return true
    }

    // Called again as the selection's handles move, so Show original follows what is selected
    override fun onPrepareActionMode(mode: ActionMode, menu: Menu): Boolean {
        val item = menu.findItem(ORIGINAL) ?: return false
        val shown = selectedOriginals().isNotEmpty()
        return (item.isVisible != shown).also { item.isVisible = shown }
    }

    override fun onActionItemClicked(mode: ActionMode, item: MenuItem): Boolean {
        val selected = selectedText()
        when (item.itemId) {
            TRANSLATE -> onTranslate?.invoke(selected)
            SPELL -> onSpell?.invoke(selected)
            ORIGINAL -> {
                val chapter = chapterOf(view)
                val indices = selectedOriginals()
                if (chapter != null && indices.isNotEmpty()) onOriginal?.invoke(chapter, indices)
            }
            WEB_SEARCH -> try {
                view.context.startActivity(webSearch(selected))
            } catch (_: ActivityNotFoundException) {
                // The app that answered the menu's check went away since
            }
            else -> return false
        }
        mode.finish()
        return true
    }

    override fun onDestroyActionMode(mode: ActionMode) = Unit

    private fun selectedText(): String {
        val start = minOf(view.selectionStart, view.selectionEnd).coerceAtLeast(0)
        val end = maxOf(view.selectionStart, view.selectionEnd).coerceAtLeast(0)
        return view.text.substring(start, end)
    }

    /** The `data-rk-src` indexes of the translated stretches the selection touches, in reading order. */
    private fun selectedOriginals(): List<Int> {
        val text = view.text as? Spanned ?: return emptyList()
        val start = minOf(view.selectionStart, view.selectionEnd).coerceAtLeast(0)
        val end = maxOf(view.selectionStart, view.selectionEnd).coerceAtLeast(0)
        if (start == end) return emptyList()
        return text.getSpans(start, end, OriginalSpan::class.java)
            .filter { text.getSpanStart(it) < end && start < text.getSpanEnd(it) }
            .sortedBy(text::getSpanStart)
            .map { it.index }
            .distinct()
    }

    private fun webSearch(query: String) =
        Intent(Intent.ACTION_WEB_SEARCH).putExtra(SearchManager.QUERY, query).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    private companion object {
        val TRANSLATE = View.generateViewId()
        val SPELL = View.generateViewId()
        val ORIGINAL = View.generateViewId()
        val WEB_SEARCH = View.generateViewId()
    }
}
