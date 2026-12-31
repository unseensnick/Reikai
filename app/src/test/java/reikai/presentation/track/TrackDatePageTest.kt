package reikai.presentation.track

import androidx.compose.material3.TimePickerState
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import eu.kanade.presentation.theme.TachiyomiPreviewTheme
import eu.kanade.presentation.track.TrackDateSelector
import io.kotest.matchers.shouldBe
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w411dp-h891dp")
class TrackDatePageTest {

    @get:Rule
    val compose = createComposeRule()

    private var confirmed = 0

    @Test
    fun `a tracker that keeps the time shows a clock beside the calendar`() {
        show(time = TimePickerState(14, 30, is24Hour = true))

        compose.onNodeWithText("14:30").performClick()
        compose.onNodeWithText("OK").assertIsEnabled().performClick()

        confirmed shouldBe 1
    }

    @Test
    fun `a tracker that keeps days shows the calendar alone`() {
        show(time = null)

        compose.onNodeWithText("9 Mar 2026").assertDoesNotExist()
        compose.onNodeWithText("OK").performClick()

        confirmed shouldBe 1
    }

    @Test
    fun `a time that is not allowed cannot be confirmed`() {
        show(time = TimePickerState(23, 59, is24Hour = true), canConfirm = false)

        compose.onNodeWithText("OK").assertIsNotEnabled()
    }

    private fun show(time: TimePickerState?, canConfirm: Boolean = true) = compose.setContent {
        TachiyomiPreviewTheme {
            TrackDateSelector(
                title = "Started reading date",
                datePickerState = rememberDatePickerState(initialSelectedDateMillis = MARCH_9),
                timePickerState = time,
                formattedDate = "9 Mar 2026",
                formattedTime = time?.let { "${it.hour}:${it.minute}" }.orEmpty(),
                canConfirm = canConfirm,
                onConfirm = { confirmed++ },
                onRemove = {},
                onDismissRequest = {},
            )
        }
    }

    private companion object {
        const val MARCH_9 = 1_773_014_400_000L
    }
}
