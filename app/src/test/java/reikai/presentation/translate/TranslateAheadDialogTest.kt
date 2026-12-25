package reikai.presentation.translate

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.StateRestorationTester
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
import org.robolectric.shadows.ShadowToast
import reikai.presentation.ComposeTestHost
import reikai.presentation.reader.ReaderChaptersLeft
import reikai.presentation.reader.ReaderTranslation
import reikai.presentation.reader.TranslateAsk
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
    private var asks = true

    // The chapter on screen, which can be another by the time the ask is answered
    private var onScreen = 7L
    private val translation = mockk<ReaderTranslation> {
        coEvery { ask(any()) } answers {
            TranslateAsk(onScreen, Billing("Claude", Payees("payee")), switchedOn = firstArg()).takeIf { asks }
        }
        every { retry() } answers { done += "at once" }
        every { setOwn(any()) } answers { done += "series on ${firstArg<Boolean?>()}" }
        every { translate(any(), any(), any()) } answers {
            val ask = firstArg<TranslateAsk>()
            val on = if (ask.switchedOn) ", series on" else ""
            done += "${ask.billing.payees.joined} for ${ask.chapterId} and ${secondArg<Int>()} more$on"
        }
        every { chaptersLeft } returns (left as Flow<Int>)
        every { stopChaptersLeft() } answers { done += "stop" }
    }
    private val restoration = StateRestorationTester(compose)

    @Before
    fun setUp() = restoration.setContent {
        ComposeTestHost {
            Column {
                val ask = rememberTranslateAsk(translation)
                TextButton(onClick = { ask(false) }) { Text("tap") }
                TextButton(onClick = { ask(true) }) { Text("tap, switched on") }
                ReaderChaptersLeft(translation)
            }
        }
    }

    private fun tap(vararg texts: String) = texts.forEach { compose.onNodeWithText(it).performClick() }

    @Test
    fun `a Translate that pays nothing asks nothing, and switches its series on where it is off`() {
        asks = false

        tap("tap", "tap, switched on")

        done shouldBe listOf("at once", "series on true")
    }

    // Asked twice, since a number picked before must not be picked again
    @Test
    fun `the tap counts for this chapter alone unless more are picked, each time it is asked`() {
        tap("tap", "This and the next 10 chapters", "Translate", "tap", "Translate")

        done shouldBe listOf(10, 0).map { "payee for 7 and $it more" }
    }

    @Test
    fun `a series showing its original is switched on with the yes, not before`() {
        tap("tap, switched on")
        done shouldBe emptyList()

        tap("Translate")

        done shouldBe listOf("payee for 7 and 0 more, series on")
    }

    // Rotated with the ask open, and the reader on another chapter by the time it is answered
    @Test
    fun `the ask outlives a rotation with what was picked, for the chapter it was opened on`() {
        tap("tap", "Another number")
        compose.onNode(hasSetTextAction()).performTextInput("12")
        onScreen = 8L

        restoration.emulateSavedInstanceStateRestore()
        tap("Translate")

        done shouldBe listOf("payee for 7 and 12 more")
    }

    @Test
    fun `a screen reader is told which choice is picked`() {
        tap("tap")
        compose.onNodeWithText("This chapter").assertIsSelected()

        tap("This and the next 5 chapters")

        compose.onNodeWithText("This and the next 5 chapters").assertIsSelected()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton))
        compose.onNodeWithText("This chapter").assertIsNotSelected()
    }

    @Test
    fun `a number that could not be kept is said`() {
        every { translation.translate(any(), any(), any()) } answers { thirdArg<() -> Unit>()() }

        tap("tap", "This and the next 5 chapters", "Translate")

        compose.runOnIdle {
            ShadowToast.getTextOfLatestToast() shouldBe "The number could not be saved, translating this chapter only"
        }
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

        done shouldBe listOf("payee for 7 and 12 more")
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
