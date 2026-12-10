package reikai.presentation.components

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedSecureTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.autofill.ContentType
import androidx.compose.ui.semantics.contentType
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import mihon.icons.materialsymbols.MaterialSymbols
import mihon.icons.materialsymbols.roundedfilled.Visibility
import mihon.icons.materialsymbols.roundedfilled.VisibilityOff
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.i18n.stringResource

/**
 * A full-width password field with a show/hide toggle, the last field of a sign-in dialog. Mihon's
 * tracker sign-in draws the same field inline in a private dialog, which stays in upstream's shape.
 */
@Composable
fun RevealableSecureTextField(
    state: TextFieldState,
    label: String,
    isError: Boolean = false,
) {
    var hidden by remember { mutableStateOf(true) }
    OutlinedSecureTextField(
        modifier = Modifier
            .fillMaxWidth()
            .semantics { contentType = ContentType.Password },
        state = state,
        label = { Text(text = label) },
        trailingIcon = {
            IconButton(onClick = { hidden = !hidden }) {
                Icon(
                    imageVector = if (hidden) {
                        MaterialSymbols.RoundedFilled.Visibility
                    } else {
                        MaterialSymbols.RoundedFilled.VisibilityOff
                    },
                    contentDescription = stringResource(
                        if (hidden) MR.strings.action_show_password else MR.strings.action_hide_password,
                    ),
                )
            }
        },
        textObfuscationMode = if (hidden) TextObfuscationMode.Hidden else TextObfuscationMode.Visible,
        keyboardOptions = KeyboardOptions(
            keyboardType = KeyboardType.Password,
            imeAction = ImeAction.Done,
        ),
        isError = isError,
    )
}

/** [RevealableSecureTextField] over a plain [text], for a dialog that keeps its value as a string; marked blank. */
@Composable
fun SecretTextField(text: String, label: String, onChange: (String) -> Unit) {
    val state = rememberTextFieldState(text)
    LaunchedEffect(state) { snapshotFlow { state.text.toString() }.collect(onChange) }
    RevealableSecureTextField(state, label, isError = text.isBlank())
}
