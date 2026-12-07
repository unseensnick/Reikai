package reikai.presentation.reader.settings

import androidx.compose.material3.FilterChip
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import reikai.presentation.reader.ReaderTranslation
import reikai.presentation.translate.TranslationLanguageDialog
import reikai.presentation.translate.targetLanguageLabel
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.components.CheckboxItem
import tachiyomi.presentation.core.components.SettingsChipRow
import tachiyomi.presentation.core.i18n.stringResource

/** The reader sheet's Translation tab: whether this series is translated, and into which language. */
@Composable
fun ReaderTranslationPage(translation: ReaderTranslation) {
    // Whatever the global switch says, or following it
    val own by translation.own.collectAsState(null)
    SettingsChipRow(MR.strings.translation_this_series) {
        listOf(
            null to MR.strings.label_default,
            true to MR.strings.translation_translate,
            false to MR.strings.translation_show_original,
        ).forEach { (on, label) ->
            FilterChip(
                selected = own == on,
                onClick = { translation.setOwn(on) },
                label = { Text(stringResource(label)) },
            )
        }
    }
    translation.bilingual?.let { flow ->
        val bilingual by flow.collectAsState(false)
        CheckboxItem(
            label = stringResource(MR.strings.pref_translation_bilingual),
            checked = bilingual,
            onClick = { translation.setBilingual(!bilingual) },
        )
    }
    TargetLanguageRow(translation)
}

/** The global target language, named so as not to read as this series' own. */
@Composable
private fun TargetLanguageRow(translation: ReaderTranslation) {
    val target by translation.targetLanguage.collectAsState("")
    var picking by rememberSaveable { mutableStateOf(false) }
    PickerRow(MR.strings.pref_translation_target_all, targetLanguageLabel(target)) { picking = true }
    if (picking) {
        TranslationLanguageDialog(target, onPick = translation::setTargetLanguage, onDismiss = { picking = false })
    }
}
