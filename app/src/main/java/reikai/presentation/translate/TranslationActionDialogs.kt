package reikai.presentation.translate

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.dp
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.components.LabeledCheckbox
import tachiyomi.presentation.core.i18n.pluralStringResource
import tachiyomi.presentation.core.i18n.stringResource

/** Asked before an [engine] that bills queues [count] chapters, so a large bill never starts unseen. */
@Composable
fun TranslateAskDialog(count: Int, engine: String, onConfirm: () -> Unit, onDismissRequest: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismissRequest,
        title = { Text(pluralStringResource(MR.plurals.translation_ask_title, count, count)) },
        text = { Text(stringResource(MR.strings.translation_ask_paid, engine)) },
        confirmButton = {
            TextButton(onClick = {
                onDismissRequest()
                onConfirm()
            }) { Text(stringResource(MR.strings.translation_translate)) }
        },
        dismissButton = { TextButton(onClick = onDismissRequest) { Text(stringResource(MR.strings.action_cancel)) } },
    )
}

@Composable
fun DeleteTranslationsDialog(count: Int, onConfirm: () -> Unit, onDismissRequest: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismissRequest,
        title = { Text(pluralStringResource(MR.plurals.translation_delete_title, count, count)) },
        text = { Text(stringResource(MR.strings.translation_delete_summary)) },
        confirmButton = {
            TextButton(onClick = {
                onDismissRequest()
                onConfirm()
            }) { Text(stringResource(MR.strings.action_delete)) }
        },
        dismissButton = { TextButton(onClick = onDismissRequest) { Text(stringResource(MR.strings.action_cancel)) } },
    )
}

/**
 * The library's Translate: the selected novels' [downloaded] chapters, or with the box ticked also the [more] that
 * are not, which are fetched from the source; the warning names a billing [engine], null for a free one.
 */
@Composable
fun LibraryTranslateDialog(
    downloaded: Int,
    more: Int,
    engine: String?,
    onConfirm: (all: Boolean) -> Unit,
    onDismissRequest: () -> Unit,
) {
    var all by rememberSaveable { mutableStateOf(false) }
    val count = if (all) downloaded + more else downloaded
    AlertDialog(
        onDismissRequest = onDismissRequest,
        title = { Text(pluralStringResource(MR.plurals.translation_ask_title, count, count)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(pluralStringResource(MR.plurals.translation_library_downloaded, downloaded, downloaded))
                if (more > 0) {
                    LabeledCheckbox(
                        label = pluralStringResource(MR.plurals.translation_library_all, more, more),
                        checked = all,
                        onCheckedChange = { all = it },
                    )
                }
                if (all) {
                    Text(
                        if (engine == null) {
                            stringResource(MR.strings.translation_library_fetch)
                        } else {
                            stringResource(MR.strings.translation_library_fetch_paid, engine)
                        },
                        color = MaterialTheme.colorScheme.error.takeIf { engine != null }
                            ?: MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                } else if (engine != null) {
                    Text(
                        stringResource(MR.strings.translation_ask_paid, engine),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = count > 0,
                onClick = {
                    onDismissRequest()
                    onConfirm(all)
                },
            ) { Text(stringResource(MR.strings.translation_translate)) }
        },
        dismissButton = { TextButton(onClick = onDismissRequest) { Text(stringResource(MR.strings.action_cancel)) } },
    )
}
