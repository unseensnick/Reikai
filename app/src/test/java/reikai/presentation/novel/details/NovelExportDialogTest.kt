package reikai.presentation.novel.details

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import io.kotest.matchers.shouldBe
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import reikai.presentation.ComposeTestHost

/** Export as EPUB's choices are read whole on a narrow phone, their row wrapping rather than their words. */
@RunWith(ParameterizedRobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w360dp-h800dp-xhdpi")
class NovelExportDialogTest(private val chip: String, private val fontScale: Float) {

    @get:Rule
    val compose = createComposeRule()

    private fun SemanticsNodeInteraction.lines(): Int {
        val layouts = mutableListOf<TextLayoutResult>()
        performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        return layouts.single().lineCount
    }

    @Test
    fun `a choice keeps its words on one line`() {
        // Set on the device, since a dialog takes its density from its own window
        RuntimeEnvironment.setFontScale(fontScale)
        val dialog =
            NovelDetailsDialog.ExportEpub(onDevice = 3, total = 3, missing = emptyList(), translates = true)
        compose.setContent { ComposeTestHost { NovelExportDialog(dialog, {}, { _, _, _, _ -> }, {}) } }

        compose.onNodeWithText(chip, useUnmergedTree = true).lines() shouldBe 1
    }

    companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0} at {1}")
        fun cases() = listOf(
            arrayOf<Any>("Original and translated", 1f),
            arrayOf<Any>("Original and translated", 1.3f),
            arrayOf<Any>("From - To", 1.8f),
        )
    }
}
