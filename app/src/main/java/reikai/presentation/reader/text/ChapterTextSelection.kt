package reikai.presentation.reader.text

import android.app.SearchManager
import android.content.ActivityNotFoundException
import android.content.Intent
import android.view.ActionMode
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.widget.TextView
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.i18n.MR

/**
 * Adds Translate, Spell as and Web search to a chapter text's selection menu, as the WebView mode's menu has them.
 * Web search is offered only when an app answers one, so it never does nothing; Translate only with [onTranslate],
 * Spell as only with [onSpell].
 */
internal class ChapterTextSelection(
    private val view: TextView,
    private val onTranslate: ((String) -> Unit)?,
    private val onSpell: ((String) -> Unit)? = null,
) : ActionMode.Callback {

    override fun onCreateActionMode(mode: ActionMode, menu: Menu): Boolean {
        if (onTranslate != null) {
            val title = view.context.stringResource(MR.strings.translation_translate)
            menu.add(Menu.NONE, TRANSLATE, Menu.CATEGORY_SECONDARY, title)
        }
        if (onSpell != null) {
            menu.add(Menu.NONE, SPELL, Menu.CATEGORY_SECONDARY, view.context.stringResource(MR.strings.spell_as))
        }
        if (webSearch("").resolveActivity(view.context.packageManager) != null) {
            val title = view.context.stringResource(MR.strings.action_web_search)
            menu.add(Menu.NONE, WEB_SEARCH, Menu.CATEGORY_SECONDARY, title)
        }
        return true
    }

    override fun onPrepareActionMode(mode: ActionMode, menu: Menu) = false

    override fun onActionItemClicked(mode: ActionMode, item: MenuItem): Boolean {
        val selected = selectedText()
        when (item.itemId) {
            TRANSLATE -> onTranslate?.invoke(selected)
            SPELL -> onSpell?.invoke(selected)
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

    private fun webSearch(query: String) =
        Intent(Intent.ACTION_WEB_SEARCH).putExtra(SearchManager.QUERY, query).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    private companion object {
        val TRANSLATE = View.generateViewId()
        val SPELL = View.generateViewId()
        val WEB_SEARCH = View.generateViewId()
    }
}
