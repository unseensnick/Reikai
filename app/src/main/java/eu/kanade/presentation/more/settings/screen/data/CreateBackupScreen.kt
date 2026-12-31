package eu.kanade.presentation.more.settings.screen.data

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewmodel.CreationExtras
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Assisted
import dev.zacsweers.metro.AssistedFactory
import dev.zacsweers.metro.AssistedInject
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metrox.viewmodel.ViewModelAssistedFactory
import dev.zacsweers.metrox.viewmodel.ViewModelAssistedFactoryKey
import dev.zacsweers.metrox.viewmodel.metroViewModel
import eu.kanade.presentation.components.AppBar
import eu.kanade.presentation.components.WarningBanner
import eu.kanade.tachiyomi.data.backup.create.BackupCreateWorker
import eu.kanade.tachiyomi.data.backup.create.BackupCreator
import eu.kanade.tachiyomi.data.backup.create.BackupOptions
import eu.kanade.tachiyomi.util.system.DeviceUtil
import eu.kanade.tachiyomi.util.system.launchOrToast
import eu.kanade.tachiyomi.util.system.toast
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import mihon.core.navigation.LocalNavigator
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.components.LabeledCheckbox
import tachiyomi.presentation.core.components.LazyColumnWithAction
import tachiyomi.presentation.core.components.SectionCard
import tachiyomi.presentation.core.components.material.Scaffold
import tachiyomi.presentation.core.i18n.stringResource

@Composable
fun CreateBackupScreen() {
    val context = LocalContext.current
    val navigator = LocalNavigator.current
    val viewModel = metroViewModel<CreateBackupViewModel>()
    val state by viewModel.state.collectAsState()
    val scope = rememberCoroutineScope()

    val chooseBackupDir = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/*"),
    ) {
        if (it != null) {
            context.contentResolver.takePersistableUriPermission(
                it,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
            )
            viewModel.createBackup(context, it)
            navigator.pop()
        }
    }

    Scaffold(
        topBar = {
            AppBar(
                title = stringResource(MR.strings.pref_create_backup),
                navigateUp = navigator::pop,
                scrollBehavior = it,
            )
        },
    ) { contentPadding ->
        LazyColumnWithAction(
            contentPadding = contentPadding,
            actionLabel = stringResource(MR.strings.action_create),
            actionEnabled = state.options.canCreate(),
            onClickAction = {
                scope.launch {
                    if (!BackupCreateWorker.isManualJobRunning(context)) {
                        chooseBackupDir.launchOrToast(context, BackupCreator.getFilename())
                    } else {
                        context.toast(MR.strings.backup_in_progress)
                    }
                }
            },
        ) {
            if (DeviceUtil.isMiui && DeviceUtil.isMiuiOptimizationDisabled()) {
                item {
                    WarningBanner(MR.strings.restore_miui_warning)
                }
            }

            item {
                SectionCard(MR.strings.label_library) {
                    Options(BackupOptions.libraryOptions, state, viewModel)
                }
            }

            item {
                SectionCard(MR.strings.label_settings) {
                    Options(BackupOptions.settingsOptions, state, viewModel)
                }
            }
        }
    }
}

@Composable
private fun Options(
    options: List<BackupOptions.Entry>,
    state: CreateBackupViewModel.State,
    model: CreateBackupViewModel,
) {
    options.forEach { option ->
        LabeledCheckbox(
            label = stringResource(option.label),
            checked = option.getter(state.options),
            onCheckedChange = {
                model.toggle(option.setter, it)
            },
            enabled = option.enabled(state.options),
        )
    }
}

// RK: assisted for the SavedStateHandle that keeps the options, as Android can close the app behind the file picker
@AssistedInject
class CreateBackupViewModel(
    @Assisted private val savedState: SavedStateHandle, // RK
) : ViewModel() {

    // RK -->
    @AssistedFactory
    @ViewModelAssistedFactoryKey(CreateBackupViewModel::class)
    @ContributesIntoMap(AppScope::class)
    fun interface Factory : ViewModelAssistedFactory {
        override fun create(extras: CreationExtras): CreateBackupViewModel = create(extras.createSavedStateHandle())

        fun create(@Assisted savedState: SavedStateHandle): CreateBackupViewModel
    }
    // RK <--

    val state: StateFlow<CreateBackupViewModel.State>
        field = MutableStateFlow<CreateBackupViewModel.State>(
            // RK
            State(savedState.get<BooleanArray>(OPTIONS)?.let(BackupOptions::fromBooleanArray) ?: BackupOptions()),
        )

    fun toggle(setter: (BackupOptions, Boolean) -> BackupOptions, enabled: Boolean) {
        state.update {
            it.copy(
                options = setter(it.options, enabled),
            )
        }
        savedState[OPTIONS] = state.value.options.asBooleanArray() // RK
    }

    fun createBackup(context: Context, uri: Uri) {
        BackupCreateWorker.startNow(context, uri, state.value.options)
    }

    @Immutable
    data class State(
        val options: BackupOptions = BackupOptions(),
    )

    // RK
    private companion object {
        const val OPTIONS = "options"
    }
}
