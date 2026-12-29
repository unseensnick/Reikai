package reikai.presentation.migrate.flow

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedIconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.navigation3.runtime.NavKey
import dev.zacsweers.metrox.viewmodel.assistedMetroViewModel
import eu.kanade.presentation.components.AppBar
import eu.kanade.presentation.components.AppBarActions
import eu.kanade.presentation.manga.components.MangaCover
import eu.kanade.presentation.util.formatChapterNumber
import eu.kanade.tachiyomi.util.system.toast
import kotlinx.coroutines.Dispatchers
import kotlinx.serialization.Serializable
import mihon.core.navigation.LocalNavigator
import mihon.icons.materialsymbols.MaterialSymbols
import mihon.icons.materialsymbols.rounded.Check
import mihon.icons.materialsymbols.rounded.DoneAll
import mihon.icons.materialsymbols.rounded.MoreVert
import mihon.icons.materialsymbols.rounded.Search
import reikai.domain.library.ContentType
import reikai.presentation.details.DetailsOpener
import reikai.presentation.details.rememberDetailsOpener
import reikai.presentation.migrate.flow.MigratingEntryRow.CommitPhase
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.components.material.Scaffold
import tachiyomi.presentation.core.components.material.padding
import tachiyomi.presentation.core.i18n.pluralStringResource
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.screens.EmptyScreen
import tachiyomi.presentation.core.screens.LoadingScreen
import kotlin.random.Random

/**
 * The shared migration list: one row per entry being migrated, with the batch commit at the bottom.
 * Serves both content types through [MigrationFlowAdapter]; nothing here branches on a content type.
 */
@Serializable
data class EntryMigrationListRoute(
    val contentType: ContentType,
    val entryIds: List<Long>,
    /** The extra search term for this run; see [MigrationTuning.extraQuery]. */
    val extraQuery: String?,
    /** Keys the picks a pushed catalogue sends back; see [MigrationPickFor]. Saved with the route. */
    internal val flowId: Long = Random.nextLong(),
) : NavKey, MigrationFlowRoute

@Composable
fun EntryMigrationListScreen(
    contentType: ContentType,
    entryIds: List<Long>,
    extraQuery: String?,
    flowId: Long,
) {
    val navigator = LocalNavigator.current
    val context = LocalContext.current
    val adapter = rememberMigrationAdapter(contentType)
    val viewModel = assistedMetroViewModel<EntryMigrationListViewModel, EntryMigrationListViewModel.Factory> {
        create(
            entryIds = entryIds,
            adapter = adapter,
            extraQuery = extraQuery,
            io = Dispatchers.IO,
        )
    }
    val state by viewModel.state.collectAsState()

    if (state.finished) {
        // A migrated row leaves the list as it succeeds, so by the time the flow pops there is
        // nothing on screen that says what happened. The count is the only report the user gets,
        // and it goes out as a toast because the screen this pops back to varies (details,
        // library, browse, history) and none of them offers a snackbar host to reach.
        val migratedCount = state.migratedCount
        val migratedMessage =
            pluralStringResource(MR.plurals.migrationFlow_migratedCount, migratedCount, migratedCount)
        LaunchedEffect(Unit) {
            if (migratedCount > 0) context.toast(migratedMessage)
            // Unwind the whole flow, not one step: the screen below is a stale flow step.
            navigator.popTo(::isOutsideMigrationFlow)
        }
        return
    }

    EntryMigrationList(state = state, viewModel = viewModel, flowId = flowId)
}

/**
 * Everything the list draws and every way out of it, over the model the screen resolved. Split from
 * the screen so a test can host it over a fake adapter, which the app graph lookup above prevents.
 */
@Composable
internal fun EntryMigrationList(
    state: EntryMigrationListViewModel.State,
    viewModel: EntryMigrationListViewModel,
    flowId: Long,
) {
    val navigator = LocalNavigator.current
    // One for the screen: a row's own would be cancelled as it scrolls away, and would not hold off a tap on another.
    val opener = rememberDetailsOpener()

    PickOutcomeToast(state.pickOutcome, viewModel::consumePickOutcome)

    // Back is guarded all the way through the commit: rows are being mutated.
    val guardExit = !state.finished && state.rows.isNotEmpty()
    BackHandler(enabled = guardExit) { viewModel.showExitConfirm() }

    // A deep pick is made on a screen pushed over this one, so it arrives once the rows are back.
    MigrationPickEffect(flowId, viewModel, ready = !state.isLoading, viewModel::takePick)

    if (state.isLoading) {
        LoadingScreen()
        return
    }

    Scaffold(
        topBar = { scrollBehavior ->
            AppBar(
                title = stringResource(MR.strings.migrationListScreenTitle),
                subtitle = if (state.rows.size > 1) "${state.searchedCount} / ${state.rows.size}" else null,
                navigateUp = {
                    if (guardExit) {
                        viewModel.showExitConfirm()
                    } else {
                        navigator.popTo(::isOutsideMigrationFlow)
                    }
                },
                scrollBehavior = scrollBehavior,
                actions = {
                    AppBarActions(
                        listOf(
                            AppBar.Action(
                                title = stringResource(MR.strings.migrationFlow_acceptAllLabel),
                                icon = MaterialSymbols.Rounded.DoneAll,
                                onClick = viewModel::acceptAll,
                                // Matches acceptAll's own guard: it refuses while anything is
                                // committing, so an enabled icon there would be a dead tap.
                                enabled = state.hasUnaccepted && !state.isBusy,
                            ),
                        ),
                    )
                },
            )
        },
        bottomBar = {
            if (state.allSearched && state.committableCount > 0 && !state.isBusy) {
                MigrationCommitBar(state.committableCount, onCommit = { viewModel.showConfirm(replace = it) })
            }
        },
    ) { contentPadding ->
        val emptyReason = state.emptyReason
        if (emptyReason != null) {
            // Never a bare blank list: each way of ending up with nothing says which one it was.
            EmptyScreen(
                stringRes = when (emptyReason) {
                    EntryMigrationListViewModel.EmptyReason.NoEntries ->
                        MR.strings.migrationFlow_emptyNoEntries
                    EntryMigrationListViewModel.EmptyReason.NoSources ->
                        MR.strings.migrationFlow_emptyNoSources
                },
                modifier = Modifier.padding(contentPadding),
            )
        } else {
            LazyColumn(contentPadding = contentPadding) {
                items(items = state.rows, key = { it.entry.id.toString() }) { row ->
                    MigrationRow(
                        row = row,
                        busy = state.isBusy,
                        viewModel = viewModel,
                        opener = opener,
                        flowId = flowId,
                        modifier = Modifier.animateItem(),
                    )
                }
            }
        }
    }

    MigrationListDialogs(
        state = state,
        onCancelCommit = viewModel::cancelCommit,
        onDismissDialog = viewModel::dismissDialog,
        onCommit = viewModel::commit,
        // Stopping abandons the flow, so it unwinds to wherever the flow was started,
        // the same as finishing: one pop would land on a stale flow step.
        onExit = {
            // A commit still running would otherwise be cancelled halfway by the pop, with
            // nothing said about what had already been written.
            viewModel.cancelCommit()
            navigator.popTo(::isOutsideMigrationFlow)
        },
    )
}

/**
 * The modal over the list. Both kinds are derived in the state (see visibleProgress / visibleDialog),
 * so at most one is non-null: this renders the rule, it does not decide it. A per-row commit shows
 * its spinner on the row and no modal at all.
 */
@Composable
internal fun MigrationListDialogs(
    state: EntryMigrationListViewModel.State,
    onCancelCommit: () -> Unit,
    onDismissDialog: () -> Unit,
    onCommit: (replace: Boolean, flags: Set<MigrationDataFlag>) -> Unit,
    onExit: () -> Unit,
) {
    state.visibleProgress?.let { batch ->
        ProgressDialog(
            done = batch.done,
            total = batch.total,
            onCancel = onCancelCommit,
        )
    }
    when (val dialog = state.visibleDialog) {
        is EntryMigrationListViewModel.Dialog.Confirm -> ConfirmDialog(
            dialog = dialog,
            onDismissRequest = onDismissDialog,
            onConfirm = { flags -> onCommit(dialog.replace, flags) },
        )
        EntryMigrationListViewModel.Dialog.ExitConfirm -> ExitDialog(
            onDismissRequest = onDismissDialog,
            onConfirm = onExit,
        )
        null -> {}
    }
}

@Composable
private fun MigrationRow(
    row: MigratingEntryRow,
    busy: Boolean,
    viewModel: EntryMigrationListViewModel,
    opener: DetailsOpener,
    flowId: Long,
    modifier: Modifier = Modifier,
) {
    val navigator = LocalNavigator.current
    // Collected inside the item so one row settling recomposes that row, not the whole list.
    val search by row.search.collectAsState()
    val commit by row.commit.collectAsState()
    val acceptance by row.acceptance.collectAsState()
    val expanded by row.expanded.collectAsState()
    val chosen = acceptance.candidate
    // The rules decide what this row offers; the screen only renders it. Two sources of truth here
    // is how Retry, Skip, Migrate now and the accept toggle all came to render on rows whose
    // handlers refused them.
    val actions = MigrationRowRules.actions(search, acceptance, commit, busy)
    val status = MigrationRowRules.status(search, acceptance, commit)

    Column(modifier = modifier) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                // The entry being migrated, as upstream's row tap opens: checking what a row is
                // before deciding its target is the reason to tap it at all.
                .clickable { row.entry.openDetails(navigator) }
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            MangaCover.Book(modifier = Modifier.width(38.dp), data = row.entry.cover)
            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(start = 10.dp),
            ) {
                Text(
                    text = row.entry.title,
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val target = MigrationRowRules.target(search, acceptance)
                if (target != null) {
                    // Its own tap, inside the row's: the target is what the user is deciding on,
                    // and upstream's result card opens it the same way.
                    Text(
                        text = target.title,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.clickable { target.openDetails(opener) },
                    )
                }
                RowStatusLine(row = row, status = status, viewModel = viewModel)
                RowCountLine(row = row, target = target)
            }
            RowTrailing(
                row = row,
                commit = commit,
                chosen = chosen,
                actions = actions,
                viewModel = viewModel,
            )
        }
        // Gated on the rules, not on `expanded` alone: a row that can no longer take a target must
        // not keep a picker whose candidates are all dead taps.
        if (expanded && actions.canPick) {
            OverridePicker(row = row, viewModel = viewModel, opener = opener, flowId = flowId)
        }
    }
}

/** The row's open override picker: a query field over per-source result strips. */
@Composable
private fun OverridePicker(
    row: MigratingEntryRow,
    viewModel: EntryMigrationListViewModel,
    opener: DetailsOpener,
    flowId: Long,
) {
    val navigator = LocalNavigator.current
    val context = LocalContext.current
    val overrides by row.overrides.collectAsState()
    var query by rememberSaveable(row.entry.id.toString()) { mutableStateOf(row.entry.title) }

    Column(modifier = Modifier.padding(bottom = 12.dp)) {
        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            label = { Text(text = stringResource(MR.strings.action_search)) },
            singleLine = true,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp),
            trailingIcon = {
                IconButton(
                    onClick = { viewModel.searchOverrides(row.entry.id, query) },
                    enabled = query.isNotBlank(),
                ) {
                    Icon(
                        imageVector = MaterialSymbols.Rounded.Search,
                        contentDescription = stringResource(MR.strings.action_search),
                    )
                }
            },
        )

        when (val state = overrides) {
            MigratingEntryRow.OverrideState.Idle -> {}
            is MigratingEntryRow.OverrideState.Strips -> {
                val showsFormat = state.strips.showsFormat
                state.strips.forEach { strip ->
                    MigrationCandidateStrip(
                        strip = strip,
                        showsFormat = showsFormat,
                        isCurrentSource = strip.sourceKey == row.entry.sourceKey,
                        onPick = { viewModel.pick(row.entry.id, it) },
                        onPreview = { it.openDetails(opener) },
                        onBrowseSource = {
                            if (!openDeepPicker(navigator, row.entry, strip.sourceKey, query, flowId)) {
                                context.toast(MR.strings.internal_error)
                            }
                        },
                    )
                }
            }
        }
    }
}

/** "SourceA -> SourceB", or the row's terminal state when it has one. */
@Composable
private fun RowStatusLine(
    row: MigratingEntryRow,
    status: MigrationRowRules.RowStatus,
    viewModel: EntryMigrationListViewModel,
) {
    // One case per meaning, so no two states can quietly share a rendering.
    val text = when (status) {
        MigrationRowRules.RowStatus.Idle -> null
        MigrationRowRules.RowStatus.Searching -> stringResource(MR.strings.loading)
        MigrationRowRules.RowStatus.NoMatch -> stringResource(MR.strings.migrationListScreen_noMatchFoundText)
        MigrationRowRules.RowStatus.SearchFailed -> stringResource(MR.strings.migrationFlow_searchFailed)
        is MigrationRowRules.RowStatus.Target ->
            produceState(status.sourceKey, status.sourceKey) {
                value = viewModel.sourceDisplayName(status.sourceKey)
            }.value
        MigrationRowRules.RowStatus.Committing -> stringResource(MR.strings.loading)
        MigrationRowRules.RowStatus.CommitFailed -> stringResource(MR.strings.migrationFlow_commitFailed)
    }
    Text(
        text = listOfNotNull(row.entry.sourceName, text).joinToString(" → "),
        style = MaterialTheme.typography.bodySmall,
        color = when (status) {
            MigrationRowRules.RowStatus.CommitFailed, MigrationRowRules.RowStatus.SearchFailed ->
                MaterialTheme.colorScheme.error
            else -> MaterialTheme.colorScheme.onSurfaceVariant
        },
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}

/**
 * Mono latest-chapter numbers, the basis prioritize-by-chapters and hide-without-updates compare on,
 * with the target's shortfall appended in the error colour when it is behind.
 */
@Composable
private fun RowCountLine(row: MigratingEntryRow, target: MigrationCandidate?) {
    val current = row.entry.latestChapter
    val targetLatest = target?.latestChapter
    if (current == null && targetLatest == null) return
    val unknown = stringResource(MR.strings.migrationListScreen_unknownLatestChapter)
    val counts = stringResource(
        MR.strings.migrationListScreen_latestChapterLabel,
        "${current?.let(::formatChapterNumber) ?: unknown} → ${targetLatest?.let(::formatChapterNumber) ?: unknown}",
    )
    val shortfall = MigrationRowRules.shortfall(current, targetLatest)
    val errorColor = MaterialTheme.colorScheme.error
    Text(
        text = buildAnnotatedString {
            append(counts)
            if (shortfall != null) {
                withStyle(SpanStyle(color = errorColor)) { append(" · ${formatChapterNumber(shortfall)}") }
            }
        },
        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun RowTrailing(
    row: MigratingEntryRow,
    commit: CommitPhase,
    chosen: MigrationCandidate?,
    actions: MigrationRowRules.RowActions,
    viewModel: EntryMigrationListViewModel,
) {
    var menuExpanded by remember { mutableStateOf(false) }
    when {
        commit is CommitPhase.Committing -> Box(
            modifier = Modifier.size(48.dp),
            contentAlignment = Alignment.Center,
        ) {
            CircularProgressIndicator(modifier = Modifier.size(20.dp))
        }
        // Offered only where the model would accept it, so Retry cannot render during another
        // row.s commit and do nothing.
        actions.canRetry -> TextButton(onClick = { viewModel.retry(row.entry.id) }) {
            Text(text = stringResource(MR.strings.action_retry))
        }
        // Accept: filled once a target is accepted, outlined while it is only a suggestion. Tapping
        // an accepted row gives the target back, which is why it stays a control and not a chip.
        actions.canAccept || actions.canUnaccept -> {
            val accepted = actions.canUnaccept
            val description = stringResource(
                if (accepted) MR.strings.migrationFlow_acceptedLabel else MR.strings.action_accept,
            )
            if (accepted) {
                FilledTonalIconButton(onClick = { viewModel.toggleAccept(row.entry.id) }) {
                    Icon(imageVector = MaterialSymbols.Rounded.Check, contentDescription = description)
                }
            } else {
                OutlinedIconButton(onClick = { viewModel.toggleAccept(row.entry.id) }) {
                    Icon(imageVector = MaterialSymbols.Rounded.Check, contentDescription = description)
                }
            }
        }
    }
    // The menu renders in every row state it has an item for: skip has to stay reachable while a row
    // is still searching, which is exactly when a hung source needs escaping.
    Box {
        IconButton(onClick = { menuExpanded = true }) {
            Icon(
                imageVector = MaterialSymbols.Rounded.MoreVert,
                contentDescription = stringResource(MR.strings.action_menu_overflow_description),
            )
        }
        DropdownMenu(expanded = menuExpanded, onDismissRequest = { menuExpanded = false }) {
            // Offered while the row is still searching (a match the user can already see is wrong
            // should not have to wait for the search to give up), but not once the row can no longer
            // take a target: opening the picker there is a panel of dead taps.
            if (actions.canPick) {
                DropdownMenuItem(
                    text = { Text(text = stringResource(MR.strings.migrationListScreen_searchManuallyActionLabel)) },
                    onClick = {
                        menuExpanded = false
                        viewModel.toggleExpanded(row.entry.id)
                    },
                )
            }
            if (actions.canCommitNow) {
                DropdownMenuItem(
                    text = { Text(text = stringResource(MR.strings.migrationListScreen_migrateNowActionLabel)) },
                    onClick = {
                        menuExpanded = false
                        viewModel.showConfirm(replace = true, single = row.entry.id)
                    },
                )
                DropdownMenuItem(
                    text = { Text(text = stringResource(MR.strings.migrationListScreen_copyNowActionLabel)) },
                    onClick = {
                        menuExpanded = false
                        viewModel.showConfirm(replace = false, single = row.entry.id)
                    },
                )
            }
            if (actions.canSkip) {
                DropdownMenuItem(
                    text = { Text(text = stringResource(MR.strings.migrationListScreen_skipActionLabel)) },
                    onClick = {
                        menuExpanded = false
                        viewModel.skipRow(row.entry.id)
                    },
                )
            }
        }
    }
}

@Composable
private fun ConfirmDialog(
    dialog: EntryMigrationListViewModel.Dialog.Confirm,
    onDismissRequest: () -> Unit,
    onConfirm: (Set<MigrationDataFlag>) -> Unit,
) {
    // Keyed on the saved set because it arrives with the async scan; re-keying seeds the checkboxes
    // once the real values land instead of leaving them on the empty first frame.
    var selected by rememberSaveable(dialog.savedFlags, stateSaver = migrationFlagSaver) {
        mutableStateOf(dialog.savedFlags)
    }
    AlertDialog(
        onDismissRequest = onDismissRequest,
        title = {
            Text(
                text = pluralStringResource(
                    if (dialog.replace) {
                        MR.plurals.migrationListScreen_migrateDialog_migrateTitle
                    } else {
                        MR.plurals.migrationListScreen_migrateDialog_copyTitle
                    },
                    dialog.count,
                    dialog.count,
                ),
            )
        },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                MigrationFlagChecks(
                    preview = dialog.preview,
                    applicable = dialog.applicableFlags,
                    selected = selected,
                    onToggle = { flag ->
                        selected = if (flag in selected) selected - flag else selected + flag
                    },
                )
                Text(
                    text = stringResource(MR.strings.migrationFlow_tracksNote),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 8.dp),
                )
                if (dialog.untouched > 0) {
                    Text(
                        text = pluralStringResource(
                            MR.plurals.migrationListScreen_migrateDialog_skipText,
                            dialog.untouched,
                            dialog.untouched,
                        ),
                        modifier = Modifier.padding(top = 8.dp),
                    )
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismissRequest) {
                Text(text = stringResource(MR.strings.migrationListScreen_migrateDialog_cancelLabel))
            }
        },
        confirmButton = {
            Button(
                onClick = { onConfirm(selected) },
                // The scan decides which checkboxes exist, so confirming before it lands could
                // migrate with a set the user never saw.
                enabled = !dialog.loadingFlags,
            ) {
                Text(
                    text = stringResource(
                        if (dialog.replace) {
                            MR.strings.migrationListScreen_migrateDialog_migrateLabel
                        } else {
                            MR.strings.migrationListScreen_migrateDialog_copyLabel
                        },
                    ),
                )
            }
        },
    )
}

@Composable
private fun ProgressDialog(
    done: Int,
    total: Int,
    onCancel: () -> Unit,
) {
    AlertDialog(
        // Deliberately not dismissable: rows are being mutated behind it.
        onDismissRequest = {},
        title = { Text(text = stringResource(MR.strings.migrationListScreenTitle)) },
        text = {
            Column {
                LinearProgressIndicator(
                    progress = {
                        if (total == 0) 0f else done.toFloat() / total
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    text = "$done / $total",
                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                    modifier = Modifier.padding(top = 8.dp),
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onCancel) {
                Text(text = stringResource(MR.strings.migrationListScreen_progressDialog_cancelLabel))
            }
        },
    )
}

/**
 * Copy and Migrate for [count] entries. Padded clear of the navigation bar itself, as upstream's own
 * action bars are: the app draws edge to edge and the host scaffold consumes only the side insets.
 */
@Composable
internal fun MigrationCommitBar(
    count: Int,
    onCommit: (replace: Boolean) -> Unit,
    windowInsets: WindowInsets = WindowInsets.navigationBars,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .windowInsetsPadding(windowInsets)
            .padding(MaterialTheme.padding.medium),
        horizontalArrangement = Arrangement.spacedBy(MaterialTheme.padding.small),
    ) {
        OutlinedButton(onClick = { onCommit(false) }, modifier = Modifier.weight(1f)) {
            Text(text = "${stringResource(MR.strings.copy)} ($count)")
        }
        Button(onClick = { onCommit(true) }, modifier = Modifier.weight(1f)) {
            Text(text = "${stringResource(MR.strings.migrate)} ($count)")
        }
    }
}

@Composable
private fun ExitDialog(onDismissRequest: () -> Unit, onConfirm: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismissRequest,
        title = { Text(text = stringResource(MR.strings.migrationListScreen_exitDialogTitle)) },
        dismissButton = {
            TextButton(onClick = onDismissRequest) {
                Text(text = stringResource(MR.strings.migrationListScreen_exitDialog_cancelLabel))
            }
        },
        confirmButton = {
            Button(onClick = onConfirm) {
                Text(text = stringResource(MR.strings.migrationListScreen_exitDialog_stopLabel))
            }
        },
    )
}
