package reikai.presentation.components

import android.view.inputmethod.EditorInfo
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.InterceptPlatformTextInput
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.WindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.window.Dialog
import androidx.core.view.inputmethod.EditorInfoCompat
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.awaitCancellation
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import tachiyomi.core.common.preference.InMemoryPreferenceStore

@OptIn(ExperimentalComposeUiApi::class)
@RunWith(RobolectricTestRunner::class)
class PrivateKeyboardTest {

    @get:Rule
    val compose = createComposeRule()

    /** What the keyboard was told of the field in focus. */
    private var told: EditorInfo? = null

    private fun isAskedNotToLearn(incognito: Boolean, place: @Composable (@Composable () -> Unit) -> Unit): Boolean {
        val preference = InMemoryPreferenceStore(
            sequenceOf(InMemoryPreferenceStore.InMemoryPreference("incognito", incognito, false)),
        ).getBoolean("incognito", false)
        compose.setContent {
            InterceptPlatformTextInput(
                interceptor = { request, _ ->
                    told = EditorInfo().also { request.createInputConnection(it) }
                    awaitCancellation()
                },
            ) {
                PrivateKeyboard(preference) {
                    place { BasicTextField(rememberTextFieldState(), Modifier.testTag("field")) }
                }
            }
        }
        compose.onNodeWithTag("field").performClick()
        compose.waitForIdle()
        return told!!.imeOptions and EditorInfoCompat.IME_FLAG_NO_PERSONALIZED_LEARNING != 0
    }

    @Test
    fun `a field asks the keyboard not to learn while incognito is on`() {
        isAskedNotToLearn(incognito = true) { it() } shouldBe true
    }

    /** Edit info is a sheet in a dialog of its own, whose window has its own input session. */
    @Test
    fun `a field in a dialog asks it too`() {
        isAskedNotToLearn(incognito = true) { field ->
            Dialog(onDismissRequest = {}) {
                // Robolectric gives a dialog's window no focus, without which no field asks for the keyboard
                CompositionLocalProvider(LocalWindowInfo provides FocusedWindow, content = field)
            }
        } shouldBe true
    }

    private object FocusedWindow : WindowInfo {
        override val isWindowFocused = true
    }

    @Test
    fun `a field asks nothing while incognito is off`() {
        isAskedNotToLearn(incognito = false) { it() } shouldBe false
    }
}
