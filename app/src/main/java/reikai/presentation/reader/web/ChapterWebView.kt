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
 * The WebView mode's page, whose selection menu adds Translate as the native renderer's does
 * (`ChapterTextSelection`). The menu is the browser's own, so the item is added as it opens and the
 * selection read from the page when it is tapped; with no [onTranslate] the menu is left as it is.
 */
internal class ChapterWebView(context: Context, private val onTranslate: ((String) -> Unit)?) : WebView(context) {

    override fun startActionMode(callback: ActionMode.Callback, type: Int): ActionMode? =
        super.startActionMode(onTranslate?.let { Translating(callback, it) } ?: callback, type)

    private inner class Translating(
        private val inner: ActionMode.Callback,
        private val translate: (String) -> Unit,
    ) : ActionMode.Callback2() {

        override fun onCreateActionMode(mode: ActionMode, menu: Menu): Boolean {
            val created = inner.onCreateActionMode(mode, menu)
            val title = context.stringResource(MR.strings.translation_translate)
            menu.add(Menu.NONE, TRANSLATE, Menu.CATEGORY_SECONDARY, title)
            return created
        }

        override fun onPrepareActionMode(mode: ActionMode, menu: Menu) = inner.onPrepareActionMode(mode, menu)

        override fun onActionItemClicked(mode: ActionMode, item: MenuItem): Boolean {
            if (item.itemId != TRANSLATE) return inner.onActionItemClicked(mode, item)
            // The answer is the selection as a JSON string, which one-element array parsing unquotes
            evaluateJavascript("window.getSelection().toString()") { json ->
                val text = runCatching { JSONArray("[$json]").getString(0) }.getOrNull()
                if (!text.isNullOrBlank()) translate(text)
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
    }
}
