package eu.kanade.presentation.more.settings.screen.data

import android.content.Context
import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.core.net.toUri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.icerock.moko.resources.StringResource
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Assisted
import dev.zacsweers.metro.AssistedFactory
import dev.zacsweers.metro.AssistedInject
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metrox.viewmodel.ManualViewModelAssistedFactory
import dev.zacsweers.metrox.viewmodel.ManualViewModelAssistedFactoryKey
import dev.zacsweers.metrox.viewmodel.assistedMetroViewModel
import eu.kanade.presentation.components.AppBar
import eu.kanade.presentation.components.WarningBanner
import eu.kanade.tachiyomi.data.backup.BackupFileValidator
import eu.kanade.tachiyomi.data.backup.restore.BackupRestoreWorker
import eu.kanade.tachiyomi.data.backup.restore.RestoreOptions
import eu.kanade.tachiyomi.util.system.DeviceUtil
import eu.kanade.tachiyomi.util.system.workManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import logcat.LogPriority
import mihon.core.metro.AppCoroutineScope
import mihon.core.navigation.LocalNavigator
import reikai.data.backup.ApprovedRepos
import reikai.data.backup.BackupRepo
import reikai.data.backup.RestoreInstallPlan
import reikai.data.backup.RestorePreview
import reikai.data.backup.RestorePreviewReader
import reikai.data.backup.StagedRestoreFiles
import reikai.data.backup.lnreader.LnReaderBackupConverter
import reikai.presentation.backup.RestoreReportRoute
import reikai.presentation.backup.restoreInstallItems
import reikai.util.runCatchingCancellable
import tachiyomi.core.common.util.lang.launchIO
import tachiyomi.core.common.util.system.logcat
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.components.LabeledCheckbox
import tachiyomi.presentation.core.components.LazyColumnWithAction
import tachiyomi.presentation.core.components.SectionCard
import tachiyomi.presentation.core.components.material.Scaffold
import tachiyomi.presentation.core.components.material.padding
import tachiyomi.presentation.core.i18n.stringResource

@Composable
fun RestoreBackupScreen(uri: String) {
    val navigator = LocalNavigator.current
    val viewModel =
        assistedMetroViewModel<RestoreBackupViewModel, RestoreBackupViewModel.Factory> { create(uri = uri) }
    val state by viewModel.state.collectAsState()

    Scaffold(
        topBar = {
            AppBar(
                title = stringResource(MR.strings.pref_restore_backup),
                navigateUp = navigator::pop,
                scrollBehavior = it,
            )
        },
    ) { contentPadding ->
        LazyColumnWithAction(
            contentPadding = contentPadding,
            actionLabel = stringResource(MR.strings.action_restore),
            actionEnabled = state.canRestore && state.options.canRestore(),
            onClickAction = {
                viewModel.startRestore()
                navigator.replace(RestoreReportRoute) // RK: the report follows the run, and keeps it afterwards
            },
        ) {
            if (DeviceUtil.isMiui && DeviceUtil.isMiuiOptimizationDisabled()) {
                item {
                    WarningBanner(MR.strings.restore_miui_warning)
                }
            }

            if (state.canRestore) {
                item {
                    SectionCard {
                        RestoreOptions.options.forEach { option ->
                            LabeledCheckbox(
                                label = stringResource(option.label),
                                checked = option.getter(state.options),
                                onCheckedChange = {
                                    viewModel.toggle(option.setter, it)
                                },
                                enabled = option.enabled(state.options), // RK
                                subtitle = state.preview?.let { previewLine(option.label, it) } // RK
                                    ?: option.summary?.let { stringResource(it) }, // RK
                            )
                        }
                    }
                }
            }

            // RK --> what the restore installs, and the backup's repos this device lacks, each to trust
            if (state.canRestore) {
                restoreInstallItems(
                    state.installs,
                    state.options.extensions,
                    state.options.extensionStores,
                    state.trusted,
                    viewModel::trust,
                )
            }
            // RK <--

            if (state.error != null) {
                errorMessageItem(state.error)
            }
        }
    }
}

private fun LazyListScope.errorMessageItem(
    error: Any?,
) {
    item {
        SectionCard {
            Column(
                modifier = Modifier.padding(horizontal = MaterialTheme.padding.medium),
                verticalArrangement = Arrangement.spacedBy(MaterialTheme.padding.small),
            ) {
                val msg = buildAnnotatedString {
                    when (error) {
                        is MissingRestoreComponents -> {
                            appendLine(stringResource(MR.strings.backup_restore_content_full))
                            // RK --> the backup's apps and plugins in no repo to install from, and its repos
                            // that could not be read
                            if (error.extensions.isNotEmpty()) {
                                appendLine()
                                withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                                    appendLine(stringResource(MR.strings.backup_restore_missing_extensions))
                                }
                                error.extensions.joinTo(
                                    this,
                                    separator = "\n- ",
                                    prefix = "- ",
                                )
                            }
                            if (error.unreadRepos.isNotEmpty()) {
                                appendLine()
                                withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                                    appendLine(stringResource(MR.strings.restore_repos_unread))
                                }
                                error.unreadRepos.joinTo(
                                    this,
                                    separator = "\n- ",
                                    prefix = "- ",
                                )
                            }
                            if (error.skippedLocal.isNotEmpty()) {
                                appendLine()
                                withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                                    appendLine(stringResource(MR.strings.restore_lnreader_local_skipped))
                                }
                                error.skippedLocal.joinTo(
                                    this,
                                    separator = "\n- ",
                                    prefix = "- ",
                                )
                            }
                            // RK <--
                            if (error.sources.isNotEmpty()) {
                                appendLine()
                                withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                                    appendLine(stringResource(MR.strings.backup_restore_missing_sources))
                                }
                                error.sources.joinTo(
                                    this,
                                    separator = "\n- ",
                                    prefix = "- ",
                                )
                            }
                            if (error.trackers.isNotEmpty()) {
                                appendLine()
                                withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                                    appendLine(stringResource(MR.strings.backup_restore_missing_trackers))
                                }
                                error.trackers.joinTo(
                                    this,
                                    separator = "\n- ",
                                    prefix = "- ",
                                )
                            }
                        }

                        is InvalidRestore -> {
                            withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                                appendLine(stringResource(MR.strings.invalid_backup_file))
                            }
                            appendLine(error.uri.toString())

                            appendLine()

                            withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                                appendLine(stringResource(MR.strings.invalid_backup_file_error))
                            }
                            appendLine(error.message)
                        }

                        else -> {
                            appendLine(error.toString())
                        }
                    }
                }

                SelectionContainer {
                    Text(text = msg)
                }
            }
        }
    }
}

@AssistedInject
class RestoreBackupViewModel(
    @Assisted private val uri: String,
    private val backupFileValidator: BackupFileValidator,
    private val context: Context,
    private val lnReaderConverter: LnReaderBackupConverter, // RK
    private val stagedFiles: StagedRestoreFiles, // RK
    private val previewReader: RestorePreviewReader, // RK
    @AppCoroutineScope private val appScope: CoroutineScope, // RK
) : ViewModel() {

    val state: StateFlow<RestoreBackupViewModel.State>
        field = MutableStateFlow<RestoreBackupViewModel.State>(State())

    @AssistedFactory
    @ManualViewModelAssistedFactoryKey
    @ContributesIntoMap(AppScope::class)
    interface Factory : ManualViewModelAssistedFactory {
        fun create(uri: String): RestoreBackupViewModel
    }

    init {
        // RK: validate now streams the file (suspend), so run it off the main thread.
        viewModelScope.launchIO {
            // RK --> the app's own copy, converted first when it is an LNReader backup, is what validates and
            // restores, so a restarted restore still reads it
            // Held in the state as soon as it exists, so a failed conversion or a closed screen still deletes it.
            val prepared = runCatchingCancellable {
                val staged = stagedFiles.stage(uri.toUri())
                state.update { it.copy(restoreUri = staged.toString()) }
                lnReaderConverter.convertIfLnReader(staged)?.also { stagedFiles.discard(staged) }
                    ?: LnReaderBackupConverter.Converted(staged, emptyList())
            }.getOrElse {
                setError(error = InvalidRestore(uri.toUri(), it.message.toString()), canRestore = false)
                return@launchIO
            }
            state.update { it.copy(restoreUri = prepared.uri.toString(), skippedLocal = prepared.skippedLocal) }
            validate(prepared.uri)
            if (state.value.canRestore) {
                runCatchingCancellable { previewReader.preview(prepared.uri) }
                    .onSuccess { preview -> state.update { it.copy(preview = preview) } }
                    .onFailure { logcat(LogPriority.WARN, it) { "Restore preview failed" } }
            }
            // RK <--
        }
    }

    fun toggle(setter: (RestoreOptions, Boolean) -> RestoreOptions, enabled: Boolean) {
        state.update {
            it.copy(
                options = setter(it.options, enabled),
            )
        }
    }

    // RK
    fun trust(repo: BackupRepo, trusted: Boolean) {
        state.update { it.copy(trusted = if (trusted) it.trusted + repo.url else it.trusted - repo.url) }
    }

    // RK: a copy no restore took is the screen's to delete
    private var restoreStarted = false

    override fun onCleared() {
        // On the app scope: a delete is disk I/O, kept off Main, and must outlive the cleared model.
        if (!restoreStarted) state.value.restoreUri?.let { appScope.launchIO { stagedFiles.discard(it.toUri()) } }
    }

    fun startRestore() {
        // RK -->
        restoreStarted = true
        // An app repo is added only under the key shown here, so the restore refuses one that changed since
        val trusted = state.value.installs.repos.filter { it.url in state.value.trusted }
        val uri = checkNotNull(state.value.restoreUri).toUri() // the staged copy
        val options = state.value.options
        // On the app scope, since keeping the repos is disk I/O and the screen is replaced right after
        appScope.launchIO {
            stagedFiles.keepTrusted(
                uri,
                ApprovedRepos(
                    apps = trusted.filterNot { it.isPluginRepo }.associate { it.url to it.signingKey.orEmpty() },
                    plugins = trusted.filter { it.isPluginRepo }.mapTo(HashSet()) { it.url },
                ),
            )
            BackupRestoreWorker.start(workManager = context.workManager, uri = uri, options = options)
        }
        // RK <--
    }

    // RK: reads the staged [file], and names the file the user picked in what it reports
    private suspend fun validate(file: Uri) {
        val picked = uri.toUri()
        val results = try {
            backupFileValidator.validate(file)
        } catch (e: Exception) {
            setError(
                error = InvalidRestore(picked, e.message.toString()),
                canRestore = false,
            )
            return
        }

        state.update { it.copy(installs = results.installs) } // RK
        if (
            results.missingSources.isNotEmpty() ||
            results.missingTrackers.isNotEmpty() ||
            results.installs.unavailable.isNotEmpty() || // RK
            results.installs.unreadRepos.isNotEmpty() || // RK
            state.value.skippedLocal.isNotEmpty() // RK
        ) {
            setError(
                error = MissingRestoreComponents(
                    picked,
                    results.missingSources,
                    results.missingTrackers,
                    results.installs.unavailable, // RK
                    results.installs.unreadRepos, // RK
                    state.value.skippedLocal, // RK
                ),
                canRestore = true,
            )
            return
        }

        setError(error = null, canRestore = true)
    }

    private fun setError(error: Any?, canRestore: Boolean) {
        state.update {
            it.copy(
                error = error,
                canRestore = canRestore,
            )
        }
    }

    @Immutable
    data class State(
        val error: Any? = null,
        val canRestore: Boolean = false,
        val options: RestoreOptions = RestoreOptions(),
        // RK --> the restore's installs, and the backup repos the user trusted by address
        val installs: RestoreInstallPlan = RestoreInstallPlan(),
        val trusted: Set<String> = emptySet(),
        // The staged copy the restore reads, and the local novels an LNReader backup could not carry
        val restoreUri: String? = null,
        val skippedLocal: List<String> = emptyList(),
        // What the restore would bring, once counted
        val preview: RestorePreview? = null,
        // RK <--
    )
}

private data class MissingRestoreComponents(
    val uri: Uri,
    val sources: List<String>,
    val trackers: List<String>,
    // RK --> in no repo to install from, and the backup's repos that could not be read
    val extensions: List<String>,
    val unreadRepos: List<String>,
    val skippedLocal: List<String>,
    // RK <--
)

private data class InvalidRestore(
    val uri: Uri? = null,
    val message: String,
)

// RK: what the preview counted for a section, under its checkbox
@Composable
private fun previewLine(section: StringResource, preview: RestorePreview): String? = when (section) {
    MR.strings.label_library ->
        stringResource(MR.strings.restore_preview_entries, preview.newEntries, preview.entriesOnDevice)
    MR.strings.categories -> stringResource(MR.strings.restore_preview_categories, preview.newCategories)
    else -> null
}
