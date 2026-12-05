package reikai.presentation.reader

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import org.jsoup.Jsoup
import reikai.novel.translate.TranslationStatus
import reikai.novel.translate.TranslationStatus.Reason
import reikai.presentation.translate.TranslationLanguageDialog
import reikai.presentation.translate.engineErrorText
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.i18n.stringResource
import java.util.Locale

/**
 * The line under the reader's top bar saying how the open chapter is shown: translated, with Show original, or as
 * its original with why and a way to translate it. Nothing is drawn for a chapter translation never touched.
 */
@Composable
fun ReaderTranslationLine(
    status: TranslationStatus,
    ownTranslation: Boolean?,
    targetLanguage: String,
    onPickLanguage: (String) -> Unit,
    onShowOriginal: () -> Unit,
    onTranslate: () -> Unit,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var picking by remember { mutableStateOf(false) }
    if (picking) TranslationLanguageDialog(targetLanguage, onPick = onPickLanguage, onDismiss = { picking = false })
    val (text, action) = when (status) {
        is TranslationStatus.Translated -> stringResource(
            MR.strings.translation_line_translated,
            Locale.forLanguageTag(status.from).getDisplayLanguage(Locale.getDefault()).ifBlank { status.from },
            status.engine,
        ) to (MR.strings.translation_show_original to onShowOriginal)
        is TranslationStatus.Polished -> stringResource(MR.strings.translation_line_polished, status.engine) to
            (MR.strings.translation_show_original to onShowOriginal)
        TranslationStatus.Off ->
            // Only a novel set to show its original says so, so it can be translated again from here
            if (ownTranslation == false) {
                stringResource(MR.strings.translation_untranslated) to (MR.strings.translation_translate to onTranslate)
            } else {
                return
            }
        is TranslationStatus.Original -> when (status.reason) {
            Reason.ENGINE_FAILED -> status.error.let { error ->
                if (error == null) {
                    stringResource(MR.strings.translation_failed)
                } else {
                    stringResource(MR.strings.translation_failed_because, engineErrorText(error))
                }
            } to
                (MR.strings.action_retry to onRetry)
            Reason.NO_ENGINE -> stringResource(MR.strings.translation_no_engine) to null
            Reason.DOWNLOADING -> stringResource(MR.strings.translation_downloading) to null
            Reason.UNSUPPORTED_LANGUAGE -> stringResource(MR.strings.translation_unsupported) to
                (MR.strings.translation_change_language to { picking = true })
            Reason.NOT_ASKED, Reason.STOPPED ->
                stringResource(MR.strings.translation_untranslated) to (MR.strings.translation_translate to onRetry)
        }
    }
    Row(
        modifier = modifier.fillMaxWidth().padding(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(text, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
        action?.let { (label, onClick) -> TextButton(onClick = onClick) { Text(stringResource(label)) } }
    }
}

/** A translated stretch's original, as plain text, selectable so it can be copied. */
@Composable
fun ReaderOriginalDialog(markup: String, onDismissRequest: () -> Unit) {
    val text = remember(markup) { Jsoup.parse(markup).text() }
    AlertDialog(
        onDismissRequest = onDismissRequest,
        title = { Text(stringResource(MR.strings.translation_original)) },
        text = { SelectionContainer { Text(text) } },
        confirmButton = { TextButton(onClick = onDismissRequest) { Text(stringResource(MR.strings.action_close)) } },
    )
}
