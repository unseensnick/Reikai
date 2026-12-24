package reikai.presentation.track

import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import eu.kanade.presentation.track.TrackerSearch
import eu.kanade.tachiyomi.data.track.model.TrackSearch
import io.kotest.matchers.shouldBe
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import reikai.presentation.ComposeTestHost

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w393dp-h640dp-xhdpi")
class TrackerSearchBarTest {

    @get:Rule
    val compose = createComposeRule()

    /** The Track bar floats over the results, so a near miss of its button must not pick the one behind it. */
    @Test
    fun `a tap beside the Track button keeps the result picked`() {
        val results = (1L..12L).map { id ->
            TrackSearch.create(1L).apply {
                remote_id = id
                title = "Result $id"
            }
        }
        val picked = mutableListOf<TrackSearch>()
        compose.setContent {
            ComposeTestHost {
                TrackerSearch(
                    state = rememberTextFieldState(),
                    onDispatchQuery = {},
                    queryResult = Result.success(results),
                    selected = results.first(),
                    onSelectedChange = { picked += it },
                    onConfirmSelection = {},
                    onDismissRequest = {},
                    supportsPrivateTracking = false,
                )
            }
        }
        val button = compose.onNodeWithText("Track").getUnclippedBoundsInRoot()

        compose.onRoot().performTouchInput {
            // In the bar's own padding above the button, then below it
            listOf(button.top - 3.dp, button.bottom + 3.dp).forEach { y ->
                down(Offset(center.x, y.toPx()))
                up()
            }
        }
        compose.waitForIdle()

        picked shouldBe emptyList()
    }
}
