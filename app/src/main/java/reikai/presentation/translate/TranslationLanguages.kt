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
import androidx.compose.ui.platform.LocalLocale
import androidx.compose.ui.unit.dp
import reikai.translate.ChapterTranslationService
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.components.RadioItem
import tachiyomi.presentation.core.i18n.stringResource
import java.util.Locale

/**
 * The languages a novel can be translated into, by code and name: blank first for the device's language, then the
 * two-letter languages by name, the ones the engines take; the three-letter rest no engine translates.
 */
fun translationTargetLanguages(deviceLabel: String): List<Pair<String, String>> =
    listOf("" to deviceLabel) + namedLanguages()

/** The languages a novel can be in: Detect ([ChapterTranslationService.AUTO]) first, then [namedLanguages]. */
fun translationSourceLanguages(detectLabel: String): List<Pair<String, String>> =
    listOf(ChapterTranslationService.AUTO to detectLabel) + namedLanguages()

private fun namedLanguages(): List<Pair<String, String>> = Locale.getISOLanguages()
    .filter { it.length == 2 }
    .map { it to Locale.forLanguageTag(it).displayLanguage }
    .filter { (code, name) -> name.isNotBlank() && name != code }
    .sortedBy { it.second.lowercase() }

/** "Device language (English)", the label blank stands for. */
@Composable
fun deviceLanguageLabel(): String =
    stringResource(MR.strings.translation_device_language, LocalLocale.current.platformLocale.displayLanguage)

/** [code]'s language in the device's language, the code itself where it names none. */
fun languageName(code: String): String = Locale.forLanguageTag(code).displayLanguage.ifBlank { code }

/** [code]'s name as the picker shows it. */
@Composable
fun targetLanguageLabel(code: String): String = if (code.isBlank()) deviceLanguageLabel() else languageName(code)

/** The language [code] names, the device's for a blank one, as Improve's label names it. */
@Composable
fun readingLanguageName(code: String): String =
    languageName(code.ifBlank { LocalLocale.current.platformLocale.toLanguageTag() })

/** [code]'s name as the source picker shows it, Detect for [ChapterTranslationService.AUTO]. */
@Composable
fun translationSourceLabel(code: String): String = if (code == ChapterTranslationService.AUTO) {
    stringResource(MR.strings.translation_detect)
} else {
    languageName(code)
}

/** Every target language, [current] marked; a pick closes it. */
@Composable
fun TranslationLanguageDialog(current: String, onPick: (String) -> Unit, onDismiss: () -> Unit) {
    val device = deviceLanguageLabel()
    val languages = remember(device) { translationTargetLanguages(device) }
    PickerDialog(
        stringResource(MR.strings.pref_translation_target_language),
        languages,
        current,
        onPick,
        onDismiss,
    )
}

/** [choices] by key and label, [current] marked, scrolling when long; a pick closes it. */
@Composable
fun PickerDialog(
    title: String,
    choices: List<Pair<String, String>>,
    current: String,
    onPick: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            LazyColumn(Modifier.heightIn(max = 420.dp)) {
                items(choices, key = { it.first }) { (code, name) ->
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
