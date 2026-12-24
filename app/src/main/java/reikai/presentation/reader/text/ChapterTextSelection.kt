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
import reikai.presentation.reader.ChapterSelectionItem
import reikai.presentation.reader.NovelViewportCallbacks
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.i18n.MR

/**
 * Adds the [ChapterSelectionItem]s and Web search to a chapter text's selection menu. Web search is offered only when an
 * app answers one, so it never does nothing, and Show original only while the selection holds a translated stretch of
 * the chapter [chapterOf] names.
 */
internal class ChapterTextSelection(
    private val view: TextView,
    private val callbacks: NovelViewportCallbacks,
    private val chapterOf: (TextView) -> Long?,
) : ActionMode.Callback {

    override fun onCreateActionMode(mode: ActionMode, menu: Menu): Boolean {
        ChapterSelectionItem.addTo(menu, view.context, callbacks.translationOn())
        menu.findItem(ChapterSelectionItem.ORIGINAL.id)?.isVisible = selectedOriginals().isNotEmpty()
        if (webSearch("").resolveActivity(view.context.packageManager) != null) {
            val title = view.context.stringResource(MR.strings.action_web_search)
            menu.add(Menu.NONE, WEB_SEARCH, Menu.CATEGORY_SECONDARY, title)
        }
        return true
    }

    // Called again as the selection's handles move, so Show original follows what is selected
    override fun onPrepareActionMode(mode: ActionMode, menu: Menu): Boolean {
        val item = menu.findItem(ChapterSelectionItem.ORIGINAL.id) ?: return false
        val shown = selectedOriginals().isNotEmpty()
        return (item.isVisible != shown).also { item.isVisible = shown }
    }

    override fun onActionItemClicked(mode: ActionMode, item: MenuItem): Boolean {
        val selected = selectedText()
        when (ChapterSelectionItem.of(item.itemId)) {
            ChapterSelectionItem.TRANSLATE -> callbacks.onTranslateAsked(selected)
            ChapterSelectionItem.SPELL -> callbacks.onSpellAsked(selected)
            ChapterSelectionItem.ORIGINAL -> {
                val chapter = chapterOf(view)
                val indices = selectedOriginals()
                if (chapter != null && indices.isNotEmpty()) callbacks.onOriginalAsked(chapter, indices)
            }
            null -> {
                if (item.itemId != WEB_SEARCH) return false
                try {
                    view.context.startActivity(webSearch(selected))
                } catch (_: ActivityNotFoundException) {
                    // The app that answered the menu's check went away since
                }
            }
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
        val WEB_SEARCH = View.generateViewId()
    }
}
