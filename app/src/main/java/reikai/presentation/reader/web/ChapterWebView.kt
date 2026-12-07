package reikai.presentation.reader.web

import android.content.Context
import android.graphics.Rect
import android.view.ActionMode
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.webkit.WebView
import org.json.JSONArray
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.i18n.MR

/**
 * The WebView mode's page, whose selection menu adds Translate and Spell as as the native renderer's does
 * (`ChapterTextSelection`). The menu is the browser's own, so the items are added as it opens and the selection read
 * from the page when one is tapped; an item whose action is null is left out, and with neither the menu is as it is.
 */
internal class ChapterWebView(
    context: Context,
    private val onTranslate: ((String) -> Unit)?,
    private val onSpell: ((String) -> Unit)? = null,
) : WebView(context) {

    private val actions = listOfNotNull(
        onTranslate?.let { Triple(TRANSLATE, MR.strings.translation_translate, it) },
        onSpell?.let { Triple(SPELL, MR.strings.spell_as, it) },
    )

    override fun startActionMode(callback: ActionMode.Callback, type: Int): ActionMode? =
        super.startActionMode(if (actions.isEmpty()) callback else Adding(callback), type)

    private inner class Adding(private val inner: ActionMode.Callback) : ActionMode.Callback2() {

        override fun onCreateActionMode(mode: ActionMode, menu: Menu): Boolean {
            val created = inner.onCreateActionMode(mode, menu)
            actions.forEach { (id, title, _) ->
                menu.add(Menu.NONE, id, Menu.CATEGORY_SECONDARY, context.stringResource(title))
            }
            return created
        }

        override fun onPrepareActionMode(mode: ActionMode, menu: Menu) = inner.onPrepareActionMode(mode, menu)

        override fun onActionItemClicked(mode: ActionMode, item: MenuItem): Boolean {
            val action = actions.firstOrNull { it.first == item.itemId }?.third
                ?: return inner.onActionItemClicked(mode, item)
            // The answer is the selection as a JSON string, which one-element array parsing unquotes
            evaluateJavascript("window.getSelection().toString()") { json ->
                val text = runCatching { JSONArray("[$json]").getString(0) }.getOrNull()
                if (!text.isNullOrBlank()) action(text)
            }
            mode.finish()
            return true
        }

        override fun onDestroyActionMode(mode: ActionMode) = inner.onDestroyActionMode(mode)

        override fun onGetContentRect(mode: ActionMode, view: View, outRect: Rect) {
            (inner as? ActionMode.Callback2)?.onGetContentRect(mode, view, outRect)
                ?: super.onGetContentRect(mode, view, outRect)
        }
    }

    private companion object {
        val TRANSLATE = View.generateViewId()
        val SPELL = View.generateViewId()
    }
}
