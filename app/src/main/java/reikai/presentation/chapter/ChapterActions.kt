package reikai.presentation.chapter

import android.net.Uri
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import reikai.data.chapter.RecentLink
import reikai.data.chapter.ReleaseRow
import reikai.domain.chapter.ReviewAction
import reikai.domain.chapter.ReviewBatch
import reikai.domain.chapter.ReviewItem
import reikai.domain.reader.ChapterTitleFormat
import reikai.presentation.components.RecoveryPurgeWarning
import reikai.presentation.reader.chapterTitle
import reikai.presentation.reader.chapterTitleWords
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.components.LabeledCheckbox
import tachiyomi.presentation.core.components.material.padding
import tachiyomi.presentation.core.i18n.stringResource

@Composable
internal fun RecoveryWorking() {
    Dialog(onDismissRequest = {}) { CircularProgressIndicator() }
}

@Composable
internal fun RecoveryFailure(onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        text = { Text(stringResource(MR.strings.recovery_action_failed)) },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(MR.strings.action_ok)) } },
    )
}

@Composable
internal fun ReviewBatchDialog(batch: ReviewBatch, apply: (ReviewBatch) -> Unit, onDismiss: () -> Unit) {
    val removing = batch.action == ReviewAction.REMOVE
    var selected by remember(batch) {
        mutableStateOf(if (removing) emptySet() else batch.changes.mapTo(mutableSetOf()) { it.row.id })
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(batch.action.label())) },
        text = {
            Column {
                if (batch.changes.isEmpty()) Text(stringResource(MR.strings.recovery_none_eligible))
                if (removing) {
                    Text(stringResource(MR.strings.recovery_cleanup_safe))
                    RecoveryPurgeWarning(batch.hasCopy)
                }
                LazyColumn(Modifier.heightIn(max = 360.dp)) {
                    items(batch.changes, key = { it.row.id }) { change ->
                        val row = change.row
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            androidx.compose.material3.Checkbox(
                                checked = row.id in selected,
                                onCheckedChange = { selected = if (it) selected + row.id else selected - row.id },
                            )
                            Column {
                                Text(row.label(distinguish = true))
                                change.target?.let { Text(stringResource(MR.strings.recovery_link_to, it.label(true))) }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(enabled = selected.isNotEmpty(), onClick = {
                apply(batch.copy(changes = batch.changes.filter { it.row.id in selected }))
            }) { Text(stringResource(batch.action.label())) }
        },
        dismissButton = { CancelReview(onDismiss) },
    )
}

internal fun ReviewAction.label() = when (this) {
    ReviewAction.LINK -> MR.strings.recovery_bulk_link
    ReviewAction.UNDO -> MR.strings.recovery_bulk_undo
    ReviewAction.REMOVE -> MR.strings.recovery_bulk_remove
}

@Composable
internal fun UndoLink(move: RecentLink, onUndo: (RecentLink) -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(MR.strings.recovery_undo_link)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(move.title, style = MaterialTheme.typography.labelLarge)
                Text(move.name)
                Text(stringResource(MR.strings.recovery_undo_hint))
            }
        },
        confirmButton = { TextButton(onClick = { onUndo(move) }) { Text(stringResource(MR.strings.action_undo)) } },
        dismissButton = { CancelReview(onDismiss) },
    )
}

@Composable
private fun CancelReview(onDismiss: () -> Unit) {
    TextButton(onClick = onDismiss) { Text(stringResource(MR.strings.action_cancel)) }
}

@Composable
private fun ReleaseRow.label(distinguish: Boolean = false): String {
    val title = ChapterTitleFormat.NUMBER_AND_NAME.chapterTitle(
        name,
        correction ?: number,
        LocalContext.current.chapterTitleWords(),
    )
    val release = if (groups.isEmpty()) title else "$title • ${groups.joinToString()}"
    if (!distinguish) return release
    // Show only the path. Two query-only addresses still need distinct local identifiers.
    val path = Uri.parse(url).encodedPath.orEmpty().takeLast(80)
    return "$release\n$path · #$id"
}

private enum class ChapterChoice { ACTIONS, PICK, REMOVE }

@Composable
internal fun ChapterActions(
    current: ReviewDialog.Actions,
    onOpen: (ReviewItem) -> Unit,
    onRemove: (ReviewItem, Boolean) -> Unit,
    onLink: (ReviewItem, ReleaseRow) -> Unit,
    onDismiss: () -> Unit,
) {
    val item = current.item
    var choice by remember(current) { mutableStateOf(ChapterChoice.ACTIONS) }
    var target by remember(current) { mutableStateOf<ReleaseRow?>(null) }
    val selected = target
    val repeated = remember(item) { item.targets.groupingBy { it.name }.eachCount().filterValues { it > 1 }.keys }
    when {
        selected == item.row -> AlertDialog(
            onDismissRequest = { target = null },
            title = { Text(item.row.name) },
            text = {
                Text(stringResource(MR.strings.recovery_restore_address_hint, item.row.label(distinguish = true)))
            },
            confirmButton = {
                TextButton(onClick = { onLink(item, item.row) }) {
                    Text(stringResource(MR.strings.recovery_restore_address))
                }
            },
            dismissButton = { CancelReview { target = null } },
        )
        selected != null -> AlertDialog(
            onDismissRequest = { target = null },
            title = { Text(stringResource(MR.strings.recovery_confirm_link)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    val sameName = item.row.name == selected.name
                    val next = selected.label(distinguish = sameName || selected.name in repeated)
                    Text(stringResource(MR.strings.recovery_link_from, item.row.label(distinguish = sameName)))
                    Text(stringResource(MR.strings.recovery_link_to, next))
                    Text(stringResource(MR.strings.recovery_link_hint))
                    if (item.downloaded) Text(stringResource(MR.strings.recovery_move_download))
                }
            },
            confirmButton = {
                TextButton(onClick = { onLink(item, selected) }) { Text(stringResource(MR.strings.recovery_link)) }
            },
            dismissButton = { CancelReview { target = null } },
        )
        choice == ChapterChoice.PICK -> PickChapter(
            item,
            repeated,
            onPick = { target = it },
            onDismiss = { choice = ChapterChoice.ACTIONS },
        )
        choice == ChapterChoice.REMOVE -> RemoveChapter(current, onRemove) { choice = ChapterChoice.ACTIONS }
        else -> AlertDialog(
            onDismissRequest = onDismiss,
            title = { Text(current.row.chapter.title, maxLines = 2) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text(current.row.sourceName, style = MaterialTheme.typography.labelMedium)
                    Text(item.row.label())
                    if (item.downloaded) {
                        TextButton(onClick = { onOpen(item) }) { Text(stringResource(MR.strings.recovery_open)) }
                    }
                    if (item.canRestore) {
                        TextButton(onClick = { target = item.row }) {
                            Text(stringResource(MR.strings.recovery_restore_address))
                        }
                    }
                    if (item.targets.isNotEmpty()) {
                        TextButton(onClick = { choice = ChapterChoice.PICK }) {
                            Text(stringResource(MR.strings.recovery_choose))
                        }
                    } else if (!item.canRestore) {
                        Text(stringResource(MR.strings.recovery_no_target), style = MaterialTheme.typography.bodySmall)
                    }
                    if (item.deletable) {
                        TextButton(onClick = { choice = ChapterChoice.REMOVE }) {
                            Text(stringResource(MR.strings.action_remove), color = MaterialTheme.colorScheme.error)
                        }
                    } else {
                        Text(stringResource(MR.strings.recovery_keep), style = MaterialTheme.typography.bodySmall)
                    }
                }
            },
            confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(MR.strings.action_close)) } },
        )
    }
}

@Composable
private fun PickChapter(
    item: ReviewItem,
    repeated: Set<String>,
    onPick: (ReleaseRow) -> Unit,
    onDismiss: () -> Unit,
) {
    var query by remember(item) { mutableStateOf("") }
    val candidates = remember(item, query) {
        if (query.isBlank()) {
            item.targets
        } else {
            item.targets.filter { row ->
                row.name.contains(query, ignoreCase = true) || row.groups.any { it.contains(query, ignoreCase = true) }
            }
        }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(MR.strings.recovery_choose)) },
        text = {
            Column {
                Text(item.row.label(), maxLines = 2, style = MaterialTheme.typography.labelLarge)
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    singleLine = true,
                    label = { Text(stringResource(MR.strings.action_search)) },
                )
                if (candidates.isEmpty()) Text(stringResource(MR.strings.error_no_match))
                LazyColumn(Modifier.heightIn(max = 360.dp)) {
                    items(candidates, key = { it.id }) { candidate ->
                        Text(
                            candidate.label(distinguish = candidate.name in repeated),
                            Modifier.fillMaxWidth().clickable { onPick(candidate) }
                                .padding(vertical = MaterialTheme.padding.medium),
                        )
                    }
                }
            }
        },
        confirmButton = { CancelReview(onDismiss) },
    )
}

@Composable
private fun RemoveChapter(
    current: ReviewDialog.Actions,
    onRemove: (ReviewItem, Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    val item = current.item
    var activity by remember(current) { mutableStateOf(false) }
    var files by remember(current) { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(MR.strings.recovery_remove)) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(MaterialTheme.padding.small),
            ) {
                Text(current.row.chapter.title, style = MaterialTheme.typography.labelLarge)
                Text(current.row.sourceName)
                Text(item.row.label())
                Text(stringResource(MR.strings.recovery_remove_hint))
                if (item.protected) {
                    LabeledCheckbox(stringResource(MR.strings.recovery_remove_activity), activity, { activity = it })
                }
                if (item.downloaded) {
                    LabeledCheckbox(stringResource(MR.strings.recovery_remove_download), files, { files = it })
                }
                RecoveryPurgeWarning(item.hasCopy)
            }
        },
        confirmButton = {
            TextButton(
                enabled = item.deletable && (!item.protected || activity) && (!item.downloaded || files),
                onClick = { onRemove(item, files) },
            ) {
                Text(stringResource(MR.strings.action_remove))
            }
        },
        dismissButton = { CancelReview(onDismiss) },
    )
}
