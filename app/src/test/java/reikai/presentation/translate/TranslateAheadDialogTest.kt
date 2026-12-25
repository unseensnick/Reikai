package reikai.presentation.translate

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import reikai.presentation.ComposeTestHost
import reikai.presentation.reader.ReaderChaptersLeft
import reikai.presentation.reader.ReaderTranslation
import reikai.presentation.reader.rememberTranslateAsk
import reikai.translate.Billing
import reikai.translate.Payees

/** The reader's Translate on an engine that charges: what the tap counts for, and what is left of it. */
@RunWith(RobolectricTestRunner::class)
class TranslateAheadDialogTest {

    @get:Rule
    val compose = createComposeRule()

    private val done = mutableListOf<String>()
    private val left = MutableStateFlow(0)
    private var charges = true
    private val translation = mockk<ReaderTranslation> {
        coEvery { billing() } answers { Billing("Claude", Payees("payee")).takeIf { charges } }
        every { retry() } answers { done += "at once" }
        every { translateAhead(any(), any()) } answers { done += "${firstArg<String>()} for ${secondArg<Int>()} more" }
        every { chaptersLeft } returns (left as Flow<Int>)
        every { stopChaptersLeft() } answers { done += "stop" }
    }

    @Before
    fun setUp() = compose.setContent {
        ComposeTestHost {
            Column {
                val ask = rememberTranslateAsk(translation)
                TextButton(onClick = ask) { Text("tap") }
                ReaderChaptersLeft(translation)
            }
        }
    }

    private fun tap(vararg texts: String) = texts.forEach { compose.onNodeWithText(it).performClick() }

    @Test
    fun `an engine that costs nothing translates at once`() {
        charges = false

        tap("tap")

        done shouldBe listOf("at once")
    }

    // Asked twice, since a number picked before must not be picked again
    @Test
    fun `the tap counts for this chapter alone unless more are picked, each time it is asked`() {
        tap("tap", "This and the next 10 chapters", "Translate", "tap", "Translate")

        done shouldBe listOf(10, 0).map { "payee for $it more" }
    }

    @Test
    fun `the ask names what charges, and how many chapters it is for`() {
        tap("tap", "This and the next 5 chapters")

        compose.onNodeWithText("Claude charges only for text with no saved translation").assertExists()
        compose.onNodeWithText("Translate 6 chapters?").assertExists()
    }

    @Test
    fun `a number can be typed, and none typed cannot be agreed to`() {
        tap("tap", "Another number")
        compose.onNodeWithText("Translate").assertIsNotEnabled()

        compose.onNode(hasSetTextAction()).performTextInput("12")
        tap("Translate")

        done shouldBe listOf("payee for 12 more")
    }

    @Test
    fun `Cancel agrees to nothing`() {
        tap("tap", "Cancel")

        done shouldBe emptyList()
    }

    @Test
    fun `the chapters left show with Stop, and nothing where none is`() {
        compose.onNodeWithText("Stop").assertDoesNotExist()

        left.value = 3
        compose.onNodeWithText("3 more chapters to translate as you read").assertExists()
        tap("Stop")

        done shouldBe listOf("stop")
    }
}
