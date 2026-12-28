package reikai.presentation.recovery

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import eu.kanade.presentation.crash.CrashScreen
import io.kotest.matchers.shouldBe
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import reikai.presentation.ComposeTestHost

@RunWith(RobolectricTestRunner::class)
class CrashRecoveryTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun `a crash offers review only for a saved copy and waits for a tap`() {
        val requests = mutableListOf<String>()
        val review = mutableStateOf<(() -> Unit)?>(null)
        compose.setContent {
            ComposeTestHost {
                CrashScreen(
                    exception = null,
                    onReviewClick = review.value,
                    onRestartClick = { requests += "restart" },
                )
            }
        }

        val button = compose.onNodeWithText("Review recovery copy")
        button.assertDoesNotExist()
        compose.runOnIdle { review.value = { requests += "review" } }
        button.assertExists()
        requests shouldBe emptyList()
        button.performClick()
        requests shouldBe listOf("review")
    }
}
