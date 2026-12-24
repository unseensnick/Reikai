package reikai.presentation.reader.text

import android.app.Activity
import android.app.SearchManager
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ResolveInfo
import android.text.Selection
import android.text.Spannable
import android.view.ActionMode
import android.view.Menu
import android.widget.TextView
import io.kotest.matchers.shouldBe
import io.mockk.mockk
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.fakes.RoboMenu
import reikai.presentation.reader.ChapterSelectionItem
import reikai.presentation.reader.selectionCallbacks

/** What the selection menu does with a selected word: translate it, or search the web when an app answers. */
@RunWith(RobolectricTestRunner::class)
class ChapterTextSelectionTest {

    private val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
    private val view = TextView(activity).apply {
        setTextIsSelectable(true)
        text = "a wonderful word"
        Selection.setSelection(text as Spannable, 2, 11)
    }
    private val menu = RoboMenu(activity)
    private val mode = mockk<ActionMode>(relaxUnitFun = true)

    private fun Menu.titled(title: String) =
        (0 until size()).map(::getItem).firstOrNull { it.title.toString() == title }

    @Test
    fun `with a search app the menu's Web search searches the selected word`() {
        searchApp()
        val callback = ChapterTextSelection(view, selectionCallbacks()) { null }
        callback.onCreateActionMode(mode, menu)

        callback.onActionItemClicked(mode, menu.titled("Web search")!!)

        shadowOf(activity).nextStartedActivity.let { it.action to it.getStringExtra(SearchManager.QUERY) } shouldBe
            (Intent.ACTION_WEB_SEARCH to "wonderful")
    }

    @Test
    fun `Translate and Spell as each hand the selected word to the reader`() {
        val asked = mutableListOf<String>()
        val callbacks =
            selectionCallbacks(onTranslate = { asked += "translate $it" }, onSpell = { asked += "spell $it" })
        val callback = ChapterTextSelection(view, callbacks) { null }
        callback.onCreateActionMode(mode, menu)

        callback.onActionItemClicked(mode, menu.findItem(ChapterSelectionItem.TRANSLATE.id))
        callback.onActionItemClicked(mode, menu.findItem(ChapterSelectionItem.SPELL.id))

        asked shouldBe listOf("translate wonderful", "spell wonderful")
    }

    @Test
    fun `with no search app the menu offers no Web search`() {
        ChapterTextSelection(view, selectionCallbacks()) { null }.onCreateActionMode(mode, menu)

        menu.titled("Web search") shouldBe null
    }

    private fun searchApp() {
        shadowOf(activity.packageManager).addResolveInfoForIntent(
            Intent(Intent.ACTION_WEB_SEARCH),
            ResolveInfo().apply {
                activityInfo = ActivityInfo().apply {
                    packageName = "search.app"
                    name = "Search"
                }
            },
        )
    }
}
