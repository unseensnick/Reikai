package reikai.presentation.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.platform.InterceptPlatformTextInput
import androidx.compose.ui.platform.PlatformTextInputInterceptor
import androidx.compose.ui.platform.PlatformTextInputMethodRequest
import androidx.core.view.inputmethod.EditorInfoCompat
import tachiyomi.core.common.preference.Preference

/**
 * Asks the keyboard to learn nothing from the text fields in [content] while [incognito] is on, as the source
 * settings' fields do ([eu.kanade.tachiyomi.util.view.setIncognito]). A keyboard may not listen.
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun PrivateKeyboard(incognito: Preference<Boolean>, content: @Composable () -> Unit) {
    val isPrivate by rememberUpdatedState(remember { incognito.changes() }.collectAsState(incognito.get()).value)
    val interceptor = remember {
        PlatformTextInputInterceptor { request, next ->
            next.startInputMethod(
                PlatformTextInputMethodRequest { info ->
                    request.createInputConnection(info).also {
                        if (isPrivate) {
                            info.imeOptions = info.imeOptions or EditorInfoCompat.IME_FLAG_NO_PERSONALIZED_LEARNING
                        }
                    }
                },
            )
        }
    }
    InterceptPlatformTextInput(interceptor, content)
}
