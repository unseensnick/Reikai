package reikai.presentation.settings.download

import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeRight
import io.kotest.matchers.shouldBe
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import reikai.domain.download.DownloadPacing
import reikai.presentation.ComposeTestHost

@RunWith(RobolectricTestRunner::class)
class DownloadDelaySliderTest {

    @get:Rule
    val compose = createComposeRule()

    /** A source asking for longer than every stop leaves one, so the slider has nowhere to go and must still draw. */
    @Test
    fun `a source slower than every stop shows its own delay and drags to nothing`() {
        val picked = mutableListOf<Long>()
        compose.setContent {
            ComposeTestHost {
                DownloadDelaySlider(
                    title = "Slow source",
                    selectedMs = 1_000L,
                    options = DownloadPacing.delayOptions(45_000L),
                    defaultMs = 45_000L,
                    onChange = { picked += it },
                )
            }
        }

        compose.onNodeWithText("45 s", substring = true).assertExists()
        val slider = compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo))
        slider.performTouchInput { swipeRight() }
        compose.waitForIdle()

        picked shouldBe emptyList()
        val range: ProgressBarRangeInfo = slider.fetchSemanticsNode().config[SemanticsProperties.ProgressBarRangeInfo]
        range.current.isNaN() shouldBe false
    }
}
