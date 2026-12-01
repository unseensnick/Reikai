package reikai.presentation.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import mihon.icons.materialsymbols.MaterialSymbols
import mihon.icons.materialsymbols.rounded.Add
import reikai.presentation.icons.ReikaiIcons
import reikai.presentation.icons.Remove
import reikai.util.asciiDecimal
import reikai.util.isDecimalMark
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.components.SettingsItemsPaddings
import tachiyomi.presentation.core.i18n.stringResource
import kotlin.math.roundToInt

/*
 * The in-reader settings sheet's controls that Mihon's settings items do not have, ported from
 * tsundoku's SettingsItems.kt (b04f9a4d3) with its hardcoded labels moved onto string resources.
 */

/**
 * A label with - and + either side of the value, stepping by [step] within [valueRange]. Tapping the
 * value asks for one directly. A value stored scaled (tenths) passes [scale], so it is typed as it reads,
 * and [valueString] for how it is shown.
 */
@Composable
fun StepperItem(
    label: String,
    value: Int,
    onChange: (Int) -> Unit,
    valueRange: IntRange,
    defaultValue: Int,
    step: Int = 1,
    scale: Int = 1,
    valueString: String = value.toString(),
) {
    var showDialog by remember { mutableStateOf(false) }
    if (showDialog) {
        StepperInputDialog(
            value = value,
            valueRange = valueRange,
            scale = scale,
            defaultValue = defaultValue,
            onDismiss = { showDialog = false },
            onConfirm = {
                onChange(it)
                showDialog = false
            },
        )
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = SettingsItemsPaddings.Horizontal, vertical = SettingsItemsPaddings.Vertical / 8),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(text = label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(
                onClick = { onChange((value - step).coerceAtLeast(valueRange.first)) },
                enabled = value > valueRange.first,
            ) {
                Icon(ReikaiIcons.Remove, contentDescription = stringResource(MR.strings.action_decrease))
            }
            val enterValue = stringResource(MR.strings.reader_settings_enter_value)
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .clickable(role = Role.Button, onClickLabel = enterValue) { showDialog = true }
                    .minimumInteractiveComponentSize(),
            ) {
                Text(text = valueString, style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center)
            }
            IconButton(
                onClick = { onChange((value + step).coerceAtMost(valueRange.last)) },
                enabled = value < valueRange.last,
            ) {
                Icon(MaterialSymbols.Rounded.Add, contentDescription = stringResource(MR.strings.action_increase))
            }
        }
    }
}

@Composable
private fun StepperInputDialog(
    value: Int,
    valueRange: IntRange,
    scale: Int,
    defaultValue: Int,
    onDismiss: () -> Unit,
    onConfirm: (Int) -> Unit,
) {
    var input by remember { mutableStateOf(unscaled(value, scale)) }
    val parsed = parseStepperInput(input, scale, valueRange)

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                stringResource(
                    MR.strings.reader_settings_value_range,
                    unscaled(valueRange.first, scale),
                    unscaled(valueRange.last, scale),
                ),
            )
        },
        text = {
            OutlinedTextField(
                value = input,
                onValueChange = { text -> input = stepperInputText(text, scale) },
                singleLine = true,
                isError = parsed == null,
                keyboardOptions = KeyboardOptions(
                    keyboardType = if (scale > 1) KeyboardType.Decimal else KeyboardType.Number,
                ),
            )
        },
        confirmButton = {
            TextButton(onClick = { parsed?.let(onConfirm) }, enabled = parsed != null) {
                Text(stringResource(MR.strings.action_ok))
            }
        },
        dismissButton = {
            Row {
                TextButton(onClick = { onConfirm(defaultValue) }) {
                    Text(stringResource(MR.strings.label_default))
                }
                TextButton(onClick = onDismiss) {
                    Text(stringResource(MR.strings.action_cancel))
                }
            }
        },
    )
}

/** What the stepper's field keeps of [text]: digits, and a decimal mark where [scale] allows one,
 *  since a keyboard types the mark the locale-formatted row shows. */
internal fun stepperInputText(text: String, scale: Int): String =
    text.filter { it.isDigit() || (scale > 1 && isDecimalMark(it)) }

/** What a person types for a stepper holding [range] in units of 1/[scale], or null for anything outside it. */
internal fun parseStepperInput(input: String, scale: Int, range: IntRange): Int? =
    asciiDecimal(input).toFloatOrNull()?.let { (it * scale).roundToInt() }?.takeIf { it in range }

/** [value] as the dialog writes it, in the default locale's decimal mark, as the row's label is. */
internal fun unscaled(value: Int, scale: Int): String =
    if (scale == 1) value.toString() else "%.${scale.toString().length - 1}f".format(value.toFloat() / scale)
