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
import android.view.MenuItem
import android.widget.TextView
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

/** What the selection menu does with a selected word: translate it, or search the web when an app answers. */
@RunWith(RobolectricTestRunner::class)
class ChapterTextSelectionTest {

    private val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
    private val view = TextView(activity).apply {
        setTextIsSelectable(true)
        text = "a wonderful word"
        Selection.setSelection(text as Spannable, 2, 11)
    }
    private val added = slot<Int>()
    private val offered = mutableListOf<String>()
    private val menu = mockk<Menu> {
        every { add(any<Int>(), capture(added), any<Int>(), any<CharSequence>()) } answers {
            offered += arg<CharSequence>(3).toString()
            mockk()
        }
    }
    private val mode = mockk<ActionMode>(relaxUnitFun = true)

    @Test
    fun `with a search app the menu's Web search searches the selected word`() {
        searchApp()
        val callback = ChapterTextSelection(view, onTranslate = null)
        callback.onCreateActionMode(mode, menu)

        callback.onActionItemClicked(mode, mockk<MenuItem> { every { itemId } returns added.captured })

        shadowOf(activity).nextStartedActivity.let { it.action to it.getStringExtra(SearchManager.QUERY) } shouldBe
            (Intent.ACTION_WEB_SEARCH to "wonderful")
    }

    @Test
    fun `the menu's Translate hands the selected word to the reader`() {
        val asked = mutableListOf<String>()
        val callback = ChapterTextSelection(view, onTranslate = { asked += it })
        callback.onCreateActionMode(mode, menu)

        callback.onActionItemClicked(mode, mockk<MenuItem> { every { itemId } returns added.captured })

        asked shouldBe listOf("wonderful")
    }

    @Test
    fun `the menu's Spell as hands the selected word to the reader`() {
        val asked = mutableListOf<String>()
        val callback = ChapterTextSelection(view, onTranslate = null, onSpell = { asked += it })
        callback.onCreateActionMode(mode, menu)

        callback.onActionItemClicked(mode, mockk<MenuItem> { every { itemId } returns added.captured })

        asked shouldBe listOf("wonderful")
    }

    /** The callback is built with the viewport, so the switch is read as each menu opens, not as it is built. */
    @Test
    fun `Translate and Spell as are offered once translation is switched on with the reader open`() {
        var on = false
        val callback = ChapterTextSelection(view, onTranslate = {}, onSpell = {}, translationOn = { on })
        callback.onCreateActionMode(mode, menu)
        val offeredOff = offered.toList()

        on = true
        callback.onCreateActionMode(mode, menu)

        (offeredOff to offered) shouldBe (emptyList<String>() to listOf("Translate", "Spell as"))
    }

    @Test
    fun `with no search app the menu offers no Web search`() {
        ChapterTextSelection(view, onTranslate = null).onCreateActionMode(mode, menu)

        added.isCaptured shouldBe false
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
