package reikai.presentation.reader.text

import android.text.Selection
import android.text.Spannable
import android.view.ActionMode
import android.widget.TextView
import io.kotest.matchers.shouldBe
import io.mockk.mockk
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.fakes.RoboMenu
import reikai.presentation.reader.ChapterSelectionItem
import reikai.presentation.reader.selectionCallbacks

/** Show original in the native renderer's selection menu: offered while a translated stretch is selected, for each. */
@RunWith(ParameterizedRobolectricTestRunner::class)
class ChapterTextSelectionOriginalTest(
    private val case: String,
    private val selected: String,
    private val shown: List<Int>?,
) {

    @Test
    fun `Show original names the translated stretches the selection touches`() {
        val view = TextView(RuntimeEnvironment.getApplication()).apply {
            setTextIsSelectable(true)
            text = chapterSpanned(
                "<p>Before <span data-rk-src=\"3\">He ran.</span> <span data-rk-src=\"4\">She hid.</span></p>",
                null,
                displayWidth = 1080,
                imageGetter = null,
            )
        }
        val start = view.text.indexOf(selected)
        Selection.setSelection(view.text as Spannable, start, start + selected.length)
        var asked: Pair<Long, List<Int>>? = null
        val callbacks = selectionCallbacks(onOriginal = { id, indices -> asked = id to indices })
        val selection = ChapterTextSelection(view, callbacks) { 7L }
        val menu = RoboMenu(view.context)
        val mode = mockk<ActionMode>(relaxed = true)
        selection.onCreateActionMode(mode, menu)
        val item = menu.findItem(ChapterSelectionItem.ORIGINAL.id)

        selection.onActionItemClicked(mode, item)

        (item.isVisible to asked) shouldBe ((shown != null) to shown?.let { 7L to it })
    }

    companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun cases() = listOf(
            arrayOf("both stretches", "ran. She", listOf(3, 4)),
            arrayOf("one stretch", "She hid", listOf(4)),
            arrayOf("untranslated text only", "Before", null),
        )
    }
}
