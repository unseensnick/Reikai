package reikai.presentation.translate

import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.components.RadioItem
import tachiyomi.presentation.core.i18n.stringResource
import java.util.Locale

/**
 * The languages a novel can be translated into, by code and name: blank first for the device's language, then the
 * two-letter languages by name, the ones the engines take; the three-letter rest no engine translates.
 */
fun translationTargetLanguages(deviceLabel: String): List<Pair<String, String>> =
    listOf("" to deviceLabel) + Locale.getISOLanguages()
        .filter { it.length == 2 }
        .map { it to Locale.forLanguageTag(it).displayLanguage }
        .filter { (code, name) -> name.isNotBlank() && name != code }
        .sortedBy { it.second.lowercase() }

/** "Device language (English)", the label blank stands for. */
@Composable
fun deviceLanguageLabel(): String =
    stringResource(MR.strings.translation_device_language, Locale.getDefault().displayLanguage)

/** [code]'s name as the picker shows it. */
@Composable
fun targetLanguageLabel(code: String): String =
    if (code.isBlank()) deviceLanguageLabel() else Locale.forLanguageTag(code).displayLanguage.ifBlank { code }

/** Every target language, [current] marked; a pick closes it. */
@Composable
fun TranslationLanguageDialog(current: String, onPick: (String) -> Unit, onDismiss: () -> Unit) {
    val device = deviceLanguageLabel()
    val languages = remember(device) { translationTargetLanguages(device) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(MR.strings.pref_translation_target_language)) },
        text = {
            LazyColumn(Modifier.heightIn(max = 420.dp)) {
                items(languages, key = { it.first }) { (code, name) ->
                    RadioItem(
                        label = name,
                        selected = code == current,
                        onClick = {
                            onPick(code)
                            onDismiss()
                        },
                    )
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(MR.strings.action_close)) } },
    )
}
