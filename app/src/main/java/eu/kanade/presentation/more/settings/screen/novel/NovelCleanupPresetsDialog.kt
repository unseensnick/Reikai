package eu.kanade.presentation.more.settings.screen.novel

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.remember
import reikai.novel.content.NovelCleanupPreset
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.components.LabeledCheckbox
import tachiyomi.presentation.core.i18n.stringResource

/** Picks which of the [offered] presets to add, none ticked, since a pattern can catch real prose on some sites. */
@Composable
fun NovelCleanupPresetsDialog(
    offered: List<NovelCleanupPreset>,
    onAdd: (List<NovelCleanupPreset>) -> Unit,
    onDismissRequest: () -> Unit,
) {
    val picked = remember { mutableStateListOf<NovelCleanupPreset>() }
    AlertDialog(
        onDismissRequest = onDismissRequest,
        title = { Text(stringResource(MR.strings.cleanup_presets_title)) },
        text = {
            Column {
                Text(stringResource(MR.strings.cleanup_presets_summary))
                offered.forEach { preset ->
                    LabeledCheckbox(
                        label = stringResource(preset.title),
                        checked = preset in picked,
                        onCheckedChange = { if (it) picked += preset else picked -= preset },
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = picked.isNotEmpty(),
                onClick = {
                    onDismissRequest()
                    onAdd(picked.toList())
                },
            ) { Text(stringResource(MR.strings.action_add)) }
        },
        dismissButton = { TextButton(onClick = onDismissRequest) { Text(stringResource(MR.strings.action_cancel)) } },
    )
}
