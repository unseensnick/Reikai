package reikai.presentation.chapter

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import reikai.domain.chapter.RecoveryAlert
import reikai.domain.chapter.RecoveryChoices
import reikai.domain.chapter.RecoveryLevel
import reikai.domain.chapter.RecoveryOptions
import reikai.domain.entry.EntryId
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.i18n.stringResource

@Composable
internal fun RecoveryOptionsDialog(options: RecoveryOptions, entry: EntryId?, onDismiss: () -> Unit) {
    var selection by rememberSaveable(options, entry) { mutableStateOf<RecoveryChoices?>(null) }
    LaunchedEffect(options, entry) { if (selection == null) selection = options.read(entry) }
    val choices = selection ?: return
    val scope = rememberCoroutineScope()
    var saving by remember { mutableStateOf(false) }
    AlertDialog(
        title = {
            Text(
                stringResource(
                    if (entry == null) MR.strings.recovery_options else MR.strings.recovery_title_options,
                ),
            )
        },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                if (entry == null) {
                    Text(stringResource(MR.strings.recovery_notifications), style = MaterialTheme.typography.titleSmall)
                }
                Column(Modifier.selectableGroup()) {
                    for (level in RecoveryLevel.entries) {
                        if (entry == null && level == RecoveryLevel.INHERIT) continue
                        val label = when (level) {
                            RecoveryLevel.INHERIT -> MR.strings.recovery_inherit
                            RecoveryLevel.QUIET -> MR.strings.recovery_quiet
                            RecoveryLevel.BALANCED -> MR.strings.recovery_balanced
                            RecoveryLevel.INFORMATIVE -> MR.strings.recovery_informative
                            RecoveryLevel.CUSTOM -> MR.strings.theme_custom
                        }
                        RecoveryRadio(stringResource(label), choices.level == level) {
                            selection = choices.copy(level = level)
                        }
                    }
                }
                if (choices.level == RecoveryLevel.CUSTOM) {
                    for (event in RecoveryAlert.entries) {
                        val label = when (event) {
                            RecoveryAlert.UNAVAILABLE -> MR.strings.recovery_notify_unavailable
                            RecoveryAlert.DISPUTED -> MR.strings.recovery_notify_disputed
                            RecoveryAlert.REPAIRED -> MR.strings.recovery_notify_repaired
                        }
                        RecoveryCheck(stringResource(label), event in choices.custom) { checked ->
                            val custom = if (checked) choices.custom + event else choices.custom - event
                            selection = choices.copy(custom = custom)
                        }
                    }
                }
                if (entry == null) {
                    RecoveryCheck(stringResource(MR.strings.recovery_review_moves), choices.review) {
                        selection = choices.copy(review = it)
                    }
                    Text(stringResource(MR.strings.recovery_cleanup), style = MaterialTheme.typography.titleSmall)
                    Text(stringResource(MR.strings.recovery_cleanup_hint), style = MaterialTheme.typography.bodySmall)
                    Column(Modifier.selectableGroup()) {
                        for (days in RecoveryChoices.presets) {
                            val label = when (days) {
                                0 -> MR.strings.off
                                7 -> MR.strings.recovery_seven_days
                                30 -> MR.strings.recovery_thirty_days
                                else -> MR.strings.recovery_ninety_days
                            }
                            RecoveryRadio(stringResource(label), choices.retention == days) {
                                selection = choices.copy(retention = days)
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(enabled = !saving, onClick = {
                saving = true
                scope.launch {
                    options.save(entry, choices)
                    onDismiss()
                }
            }) { Text(stringResource(MR.strings.action_save)) }
        },
        dismissButton = {
            TextButton(enabled = !saving, onClick = onDismiss) { Text(stringResource(MR.strings.action_cancel)) }
        },
        onDismissRequest = { if (!saving) onDismiss() },
    )
}

@Composable
private fun RecoveryRadio(label: String, selected: Boolean, onClick: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
            .selectable(selected, role = Role.RadioButton, onClick = onClick),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected, onClick = null)
        Text(label)
    }
}

@Composable
private fun RecoveryCheck(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
            .toggleable(checked, role = Role.Checkbox, onValueChange = onChange),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(checked, onCheckedChange = null)
        Text(label)
    }
}
