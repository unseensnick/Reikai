package reikai.presentation.chapter

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.navigation3.runtime.NavKey
import dev.zacsweers.metrox.viewmodel.assistedMetroViewModel
import eu.kanade.presentation.components.AppBar
import kotlinx.serialization.Serializable
import mihon.core.navigation.LocalNavigator
import mihon.icons.materialsymbols.MaterialSymbols
import mihon.icons.materialsymbols.rounded.Settings
import reikai.data.chapter.RecentLink
import reikai.domain.chapter.ReviewAction
import reikai.domain.entry.EntryId
import reikai.domain.library.contentType
import reikai.domain.reader.ChapterProgress
import reikai.presentation.components.ContentTypeBadge
import reikai.presentation.components.progressWhileUnread
import reikai.presentation.components.readProgressLabel
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.components.FastScrollLazyColumn
import tachiyomi.presentation.core.components.material.Scaffold
import tachiyomi.presentation.core.components.material.padding
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.screens.EmptyScreen
import tachiyomi.presentation.core.screens.LoadingScreen
import java.text.DateFormat
import java.util.Date

@Serializable
data class UnavailableChaptersRoute(val entry: EntryId? = null) : NavKey

@Composable
fun UnavailableChaptersScreen(entry: EntryId?) {
    val navigator = LocalNavigator.current
    val viewModel = assistedMetroViewModel<UnavailableChaptersViewModel, UnavailableChaptersViewModel.Factory> {
        create(entry)
    }
    val rows by viewModel.state.collectAsState()
    val moves by viewModel.moves.collectAsState()
    val dialog by viewModel.dialog.collectAsState()
    UnavailableChaptersContent(
        rows = if (moves == null) null else rows,
        showType = entry == null,
        navigateUp = navigator::pop,
        moves = moves.orEmpty(),
        onInspect = viewModel::inspect,
        onMove = viewModel::select,
        onDecide = viewModel::decide,
        onBatch = viewModel::preview,
        onSettings = viewModel::settings,
    )
    when (val current = dialog) {
        null -> Unit
        ReviewDialog.Working -> RecoveryWorking()
        ReviewDialog.Failed -> RecoveryFailure(viewModel::dismiss)
        ReviewDialog.Settings -> RecoveryOptionsDialog(viewModel.options, entry, viewModel::dismiss)
        is ReviewDialog.Offline -> OfflineChapter(current.release, viewModel::dismiss)
        is ReviewDialog.Batch -> ReviewBatchDialog(current.batch, viewModel::applyBatch, viewModel::dismiss)
        is ReviewDialog.Skipped -> AlertDialog(
            onDismissRequest = viewModel::dismiss,
            text = { Text(stringResource(MR.strings.recovery_skipped_count, current.count)) },
            confirmButton = { TextButton(onClick = viewModel::dismiss) { Text(stringResource(MR.strings.action_ok)) } },
        )
        is ReviewDialog.Undo -> UndoLink(current.move, viewModel::undo, viewModel::dismiss)
        is ReviewDialog.Actions -> ChapterActions(
            current,
            onOpen = viewModel::open,
            onRemove = viewModel::remove,
            onLink = viewModel::link,
            onDismiss = viewModel::dismiss,
        )
    }
}

@Composable
internal fun UnavailableChaptersContent(
    rows: List<UnavailableRow>?,
    showType: Boolean,
    navigateUp: () -> Unit,
    moves: List<RecentLink> = emptyList(),
    onInspect: (UnavailableRow) -> Unit = {},
    onMove: (RecentLink) -> Unit = {},
    onSettings: () -> Unit = {},
    onDecide: (RecentLink, Boolean) -> Unit = { _, _ -> },
    onBatch: (EntryId, ReviewAction) -> Unit = { _, _ -> },
) {
    // visibleMoves puts pending work first. A large address change must not bury the unavailable rows.
    val changes = remember(moves) { moves.filter { it.previousName != null } }
    val completed = remember(moves) { moves.filter { !it.pending && it.previousName == null } }
    Scaffold(
        topBar = {
            AppBar(
                title = stringResource(MR.strings.unavailable_chapters),
                navigateUp = navigateUp,
                actions = {
                    IconButton(onClick = onSettings) {
                        Icon(MaterialSymbols.Rounded.Settings, stringResource(MR.strings.action_settings))
                    }
                },
                scrollBehavior = it,
            )
        },
    ) { padding ->
        when {
            rows == null -> LoadingScreen(Modifier.padding(padding))
            rows.isEmpty() && moves.isEmpty() ->
                EmptyScreen(MR.strings.unavailable_chapters_empty, Modifier.padding(padding))
            else -> FastScrollLazyColumn(Modifier.fillMaxSize(), contentPadding = padding) {
                recentLinks(moves.filter { it.pending }, showType, onMove)
                if (changes.isNotEmpty()) {
                    item {
                        Text(
                            stringResource(MR.strings.recovery_changed_by_source),
                            Modifier.padding(MaterialTheme.padding.medium),
                            style = MaterialTheme.typography.titleMedium,
                        )
                    }
                    items(changes, key = { "label-${it.sequence}" }) { change ->
                        Column(Modifier.fillMaxWidth().padding(horizontal = MaterialTheme.padding.medium)) {
                            Text(change.title, style = MaterialTheme.typography.labelMedium)
                            Text("${change.previousName} → ${change.name}")
                            Text(
                                DateFormat.getDateInstance().format(Date(checkNotNull(change.changedAt))),
                                style = MaterialTheme.typography.bodySmall,
                            )
                            Row {
                                TextButton(onClick = {
                                    onDecide(change, false)
                                }) { Text(stringResource(MR.strings.recovery_accept)) }
                                TextButton(onClick = {
                                    onDecide(change, true)
                                }) { Text(stringResource(MR.strings.recovery_separate)) }
                            }
                        }
                    }
                }
                val owners = rows.groupBy { it.entry }
                for ((owner, records) in owners) {
                    if (records.size > 1) {
                        item {
                            Column(Modifier.padding(horizontal = MaterialTheme.padding.medium)) {
                                Text(records.first().chapter.title, style = MaterialTheme.typography.titleSmall)
                                TextButton(onClick = {
                                    onBatch(owner, ReviewAction.LINK)
                                }) { Text(stringResource(MR.strings.recovery_bulk_link)) }
                                TextButton(onClick = {
                                    onBatch(owner, ReviewAction.REMOVE)
                                }) { Text(stringResource(MR.strings.recovery_bulk_remove)) }
                            }
                        }
                    }
                }
                if (rows.isNotEmpty()) {
                    item(contentType = "explanation") {
                        Text(
                            text = stringResource(MR.strings.unavailable_chapters_explanation),
                            modifier = Modifier.padding(MaterialTheme.padding.medium),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                }
                items(
                    items = rows,
                    key = { "${it.entry.contentType}-${it.chapter.id}" },
                    contentType = { "chapter" },
                ) { row ->
                    UnavailableChapterItem(row, showType, onInspect)
                }
                for ((key, links) in completed.groupBy { it.type to it.owner }) {
                    if (links.count { !it.undoBlocked } > 1) {
                        item {
                            val owner = if (key.first ==
                                reikai.domain.library.StoredType.MANGA
                            ) {
                                EntryId.Manga(key.second)
                            } else {
                                EntryId.Novel(key.second)
                            }
                            TextButton(onClick = { onBatch(owner, ReviewAction.UNDO) }) {
                                Text(links.first().title + " · " + stringResource(MR.strings.recovery_bulk_undo))
                            }
                        }
                    }
                }
                recentLinks(completed, showType, onMove)
            }
        }
    }
}

private fun LazyListScope.recentLinks(links: List<RecentLink>, showType: Boolean, onMove: (RecentLink) -> Unit) {
    if (links.isEmpty()) return
    if (!links.first().pending) {
        item(contentType = "changes") {
            Text(
                stringResource(MR.strings.recovery_links),
                Modifier.padding(MaterialTheme.padding.medium),
                style = MaterialTheme.typography.titleMedium,
            )
        }
    }
    items(
        items = links,
        key = { "move-${it.type}-${it.owner}-${it.id}-${it.sequence}" },
        contentType = { "move" },
    ) { move ->
        RecentLinkItem(move, showType, onMove)
    }
}

@Composable
private fun RecentLinkItem(move: RecentLink, showType: Boolean, onMove: (RecentLink) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = MaterialTheme.padding.medium),
        horizontalArrangement = Arrangement.spacedBy(MaterialTheme.padding.small),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (showType) ContentTypeBadge(move.type.contentType)
        Column(Modifier.weight(1f)) {
            Text(move.title, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
            Text(move.name, style = MaterialTheme.typography.titleSmall)
            if (move.pending || move.undoBlocked) {
                val reason = if (move.pending) MR.strings.recovery_pending else MR.strings.recovery_undo_blocked
                Text(stringResource(reason), style = MaterialTheme.typography.bodySmall)
            }
        }
        TextButton(onClick = { onMove(move) }, enabled = !move.undoBlocked) {
            Text(stringResource(if (move.pending) MR.strings.action_retry else MR.strings.action_undo))
        }
    }
}

@Composable
private fun UnavailableChapterItem(row: UnavailableRow, showType: Boolean, onInspect: (UnavailableRow) -> Unit) {
    val chapter = row.chapter
    val position = when (row.entry) {
        is EntryId.Manga -> ChapterProgress.Pages(chapter.progress.toInt(), chapter.pageCount)
        is EntryId.Novel -> ChapterProgress.Percent.clamped(chapter.progress)
    }
    val status = readProgressLabel(progressWhileUnread(position, chapter.read)) ?: stringResource(
        when {
            chapter.read -> MR.strings.label_read_chapters
            position.hasStarted -> MR.strings.label_started
            else -> MR.strings.unread
        },
    )
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onInspect(row) }
            .padding(horizontal = MaterialTheme.padding.medium, vertical = MaterialTheme.padding.small),
    ) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(MaterialTheme.padding.small),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (showType) ContentTypeBadge(row.entry.contentType)
            Text(chapter.title, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
        }
        Text(chapter.name, style = MaterialTheme.typography.titleSmall)
        Text(
            text = listOfNotNull(
                row.sourceName,
                DateFormat.getDateInstance().format(Date(chapter.since)),
                stringResource(
                    if (chapter.confirmed) MR.strings.recovery_removed else MR.strings.recovery_review_needed,
                ),
                if (chapter.downloaded) stringResource(MR.strings.recovery_file_kept) else null,
                status,
                if (chapter.bookmark) stringResource(MR.strings.action_filter_bookmarked) else null,
            ).joinToString(" • "),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
