package reikai.presentation.reader

import android.app.Activity
import android.view.ActionMode
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.Robolectric
import org.robolectric.fakes.RoboMenu
import reikai.presentation.reader.text.ChapterTextSelection
import reikai.presentation.reader.web.ChapterWebView

/** Both renderers' selection menus offer the same translation items, the switch read as each menu opens. */
@RunWith(ParameterizedRobolectricTestRunner::class)
class ChapterSelectionConformanceTest(
    private val renderer: String,
    private val menuOf: (Activity, NovelViewportCallbacks) -> ActionMode.Callback,
) {

    @Test
    fun `the menu offers its translation items only while translation is on`() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        var on = false
        val callback = menuOf(activity, selectionCallbacks(translationOn = { on }))
        fun offered() = RoboMenu(activity).also { callback.onCreateActionMode(mockk(relaxed = true), it) }
            .let { menu -> ChapterSelectionItem.entries.filter { menu.findItem(it.id) != null } }
        val whileOff = offered()

        on = true

        whileOff shouldBe emptyList()
        offered() shouldBe ChapterSelectionItem.entries
    }

    companion object {
        // Takes what a view under it opens a menu with, as the window would
        private class Host(activity: Activity) : FrameLayout(activity) {
            var opened: ActionMode.Callback? = null

            override fun startActionModeForChild(child: View, callback: ActionMode.Callback, type: Int): ActionMode? {
                opened = callback
                return null
            }
        }

        private fun nativeMenu(activity: Activity, callbacks: NovelViewportCallbacks): ActionMode.Callback =
            ChapterTextSelection(TextView(activity), callbacks) { null }

        private fun webMenu(activity: Activity, callbacks: NovelViewportCallbacks): ActionMode.Callback {
            val host = Host(activity)
            val page = ChapterWebView(activity, callbacks).also(host::addView)
            val browsers = mockk<ActionMode.Callback> { every { onCreateActionMode(any(), any()) } returns true }
            page.startActionMode(browsers, ActionMode.TYPE_FLOATING)
            return host.opened!!
        }

        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun renderers() = listOf(arrayOf("native", ::nativeMenu), arrayOf("WebView", ::webMenu))
    }
}
