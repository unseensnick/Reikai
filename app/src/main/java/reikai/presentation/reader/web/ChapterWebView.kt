package reikai.presentation.reader.web

import android.content.Context
import android.graphics.Rect
import android.view.ActionMode
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.webkit.WebView
import eu.kanade.tachiyomi.util.system.toast
import org.json.JSONArray
import reikai.presentation.reader.ChapterSelectionItem
import reikai.presentation.reader.NovelViewportCallbacks
import tachiyomi.i18n.MR

/**
 * The WebView mode's page, whose selection menu adds the [ChapterSelectionItem]s as the native renderer's does
 * (`ChapterTextSelection`). The menu is the browser's own, so the items are added as it opens and the selection read
 * from the page when one is tapped.
 */
internal class ChapterWebView(context: Context, private val callbacks: NovelViewportCallbacks) : WebView(context) {

    override fun startActionMode(callback: ActionMode.Callback, type: Int): ActionMode? =
        super.startActionMode(Adding(callback), type)

    private inner class Adding(private val inner: ActionMode.Callback) : ActionMode.Callback2() {

        override fun onCreateActionMode(mode: ActionMode, menu: Menu): Boolean {
            val created = inner.onCreateActionMode(mode, menu)
            ChapterSelectionItem.addTo(menu, context, callbacks.translationOn())
            return created
        }

        override fun onPrepareActionMode(mode: ActionMode, menu: Menu) = inner.onPrepareActionMode(mode, menu)

        override fun onActionItemClicked(mode: ActionMode, item: MenuItem): Boolean {
            when (ChapterSelectionItem.of(item.itemId)) {
                ChapterSelectionItem.TRANSLATE -> withSelection(callbacks.onTranslateAsked)
                ChapterSelectionItem.SPELL -> withSelection(callbacks.onSpellAsked)
                // The page asks the host itself, so the dialog opens through the document token's gate
                ChapterSelectionItem.ORIGINAL ->
                    evaluateJavascript("window.rkReader.openSelectedOriginals()") { opened ->
                        if (opened != "true") context.toast(MR.strings.translation_nothing_translated_selected)
                    }
                null -> return inner.onActionItemClicked(mode, item)
            }
            mode.finish()
            return true
        }

        // The answer is the selection as a JSON string, which one-element array parsing unquotes
        private fun withSelection(action: (String) -> Unit) =
            evaluateJavascript("window.getSelection().toString()") { json ->
                val text = runCatching { JSONArray("[$json]").getString(0) }.getOrNull()
                if (!text.isNullOrBlank()) action(text)
            }

        override fun onDestroyActionMode(mode: ActionMode) = inner.onDestroyActionMode(mode)

        override fun onGetContentRect(mode: ActionMode, view: View, outRect: Rect) {
            (inner as? ActionMode.Callback2)?.onGetContentRect(mode, view, outRect)
                ?: super.onGetContentRect(mode, view, outRect)
        }
    }
}
