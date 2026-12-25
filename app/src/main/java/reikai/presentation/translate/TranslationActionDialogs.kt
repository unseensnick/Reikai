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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import dev.icerock.moko.resources.StringResource
import reikai.translate.Billing
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.components.LabeledCheckbox
import tachiyomi.presentation.core.i18n.pluralStringResource
import tachiyomi.presentation.core.i18n.stringResource

/**
 * Asked before [count] chapters queue on an engine that bills ([billing]), or past the size the user set; [again] for
 * chapters paid for whole, whatever is kept of them. A yes calls [onConfirm] alone, which closes it, so a caller can
 * undo on a no what it did for the ask.
 */
@Composable
fun TranslateAskDialog(
    count: Int,
    billing: Billing?,
    again: Boolean,
    onConfirm: () -> Unit,
    onDismissRequest: () -> Unit,
) {
    AskDialog(
        title = pluralStringResource(MR.plurals.translation_ask_title, count, count),
        confirm = MR.strings.translation_translate,
        onConfirm,
        onDismissRequest,
    ) {
        when {
            billing == null -> Text(stringResource(MR.strings.translation_ask_many))
            again -> PaidNotice(billing, MR.strings.translation_ask_paid)
            else -> PaidNotice(billing)
        }
    }
}

/**
 * Asked before [count] chapters are exported translated on an engine that bills ([billing]), answered as
 * [TranslateAskDialog] is. Asked of finished chapters too, as after a change of engine or prompt their text is paid for.
 */
@Composable
fun ExportAskDialog(count: Int, billing: Billing, onConfirm: () -> Unit, onDismissRequest: () -> Unit) {
    AskDialog(
        title = pluralStringResource(MR.plurals.translation_export_ask_title, count, count),
        confirm = MR.strings.export,
        onConfirm,
        onDismissRequest,
    ) { PaidNotice(billing) }
}

@Composable
private fun AskDialog(
    title: String,
    confirm: StringResource,
    onConfirm: () -> Unit,
    onDismissRequest: () -> Unit,
    text: @Composable () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismissRequest,
        title = { Text(title) },
        text = text,
        confirmButton = { TextButton(onClick = onConfirm) { Text(stringResource(confirm)) } },
        dismissButton = { TextButton(onClick = onDismissRequest) { Text(stringResource(MR.strings.action_cancel)) } },
    )
}

/** Asked before [count] chapters' translations go, naming what charges ([billing]) to translate them again, if any. */
@Composable
fun DeleteTranslationsDialog(count: Int, billing: Billing?, onConfirm: () -> Unit, onDismissRequest: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismissRequest,
        title = { Text(pluralStringResource(MR.plurals.translation_delete_title, count, count)) },
        text = {
            Text(
                billing?.let { stringResource(MR.strings.translation_delete_summary_paid, it.engine) }
                    ?: stringResource(MR.strings.translation_delete_summary),
            )
        },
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
 * What [billing] charges for, said by [charges], and the requests Check page readings may add on it, when it may.
 */
@Composable
private fun PaidNotice(
    billing: Billing,
    charges: StringResource = MR.strings.translation_ask_kept,
    color: Color = Color.Unspecified,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(stringResource(charges, billing.engine), color = color)
        if (billing.rereads) Text(stringResource(MR.strings.translation_ask_rereads))
    }
}

/**
 * The library's Translate: the selected novels' [downloaded] chapters, or with the box ticked also the [more] that
 * are not, which are fetched from the source; the warning names what bills ([billing]), null for a free engine.
 */
@Composable
fun LibraryTranslateDialog(
    downloaded: Int,
    more: Int,
    billing: Billing?,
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
                when {
                    billing == null -> if (all) {
                        Text(
                            stringResource(MR.strings.translation_library_fetch),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                    // Fetching more chapters to translate on an engine that charges is the larger bill, so it stands out
                    all -> PaidNotice(
                        billing,
                        MR.strings.translation_library_fetch_paid,
                        MaterialTheme.colorScheme.error,
                    )
                    else -> PaidNotice(billing)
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
