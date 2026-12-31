package eu.kanade.tachiyomi.ui.browse.extension

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.binding
import dev.zacsweers.metrox.viewmodel.ViewModelKey
import eu.kanade.domain.base.BasePreferences
import eu.kanade.domain.extension.interactor.GetExtensionsByType
import eu.kanade.domain.extension.model.Extensions
import eu.kanade.tachiyomi.extension.ExtensionManager
import eu.kanade.tachiyomi.extension.model.Extension
import eu.kanade.tachiyomi.extension.model.InstallStep
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.WhileSubscribed
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import mihon.domain.extension.interactor.GetExtensionStoreCountAsFlow
import reikai.data.extension.ExtensionUpdateRun
import reikai.data.extension.ExtensionUpdateTask
import reikai.domain.source.SourceKey
import reikai.novel.source.novelSourceId
import tachiyomi.core.common.util.lang.launchIO
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

@Inject
@ViewModelKey
@ContributesIntoMap(AppScope::class, binding = binding<ViewModel>())
class ExtensionsViewModel(
    basePreferences: BasePreferences,
    private val extensionManager: ExtensionManager,
    getExtensions: GetExtensionsByType,
    // RK: the shared Extensions list tells "no stores added" from "the stores returned nothing".
    getExtensionStoreCount: GetExtensionStoreCountAsFlow,
    private val updateRun: ExtensionUpdateRun, // RK
) : ViewModel() {

    // RK -->
    // Stripped to a provider for the shared Extensions engine, which sections, searches and filters
    // the one list both content types render into. What is left is the apk data and the verbs.
    // The four lists stay as the interactor partitioned them, so the provider reads a row's section
    // off which list it came from rather than deriving that split a second time.
    // What the list is built from resets once stopped, as ExtensionsEngine.state does, so a reopened
    // list never starts from a stale one.
    private val listSharing = SharingStarted.WhileSubscribed(5.seconds, replayExpiration = Duration.ZERO)
    val extensions: StateFlow<Extensions?> = getExtensions.subscribe()
        .flowOn(Dispatchers.IO)
        .stateIn(viewModelScope, listSharing, null)

    /** The novel apks, partitioned the same way; the verbs below serve both kinds. */
    val novelExtensions: StateFlow<Extensions?> = getExtensions.subscribe(Extension.Kind.TACHIYOMI_NOVEL)
        .flowOn(Dispatchers.IO)
        .stateIn(viewModelScope, listSharing, null)

    val currentDownloads: StateFlow<Map<String, InstallStep>>
        field = MutableStateFlow<Map<String, InstallStep>>(hashMapOf())

    // RK: Update all's steps, from a run that outlives this screen
    val updateSteps: StateFlow<Map<String, InstallStep>> = updateRun.steps

    /** Whether an extension store is added at all, so an empty list can say which kind of empty. */
    val hasRepos: StateFlow<Boolean> = getExtensionStoreCount()
        .map { it > 0 }
        .stateIn(viewModelScope, listSharing, true)

    /** Whether installing needs the system's install-unknown-apps permission granted first. */
    val needsInstallPermission: StateFlow<Boolean> = basePreferences.extensionInstaller.changes()
        .map { it.requiresSystemPermission }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5.seconds), false)
    // RK <--

    val isRefreshing: StateFlow<Boolean>
        field = MutableStateFlow(false)

    init {
        viewModelScope.launchIO { findAvailableExtensions() }
    }

    // RK -->
    // Leaving the screen stops the collector without dismissing a system install prompt.
    private class StandaloneInstallCancelled : CancellationException()

    private val installJobs = ConcurrentHashMap<String, Job>()

    fun installExtension(extension: Extension.Available) = startInstall(extension) {
        extensionManager.installExtension(extension)
    }

    fun updateExtension(extension: Extension.Installed) = startInstall(extension) {
        extensionManager.updateExtension(extension)
    }

    private fun startInstall(extension: Extension, install: () -> Flow<InstallStep>) {
        val key = extension.pkgName
        if (updateRun.owns(key)) return
        updateRun.clearError(key)
        val job = viewModelScope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
            install().collectToInstallUpdate(extension)
        }
        if (installJobs.putIfAbsent(key, job) != null) {
            job.cancel()
            return
        }
        job.invokeOnCompletion { cause ->
            try {
                if (cause is StandaloneInstallCancelled) extensionManager.cancelInstallUpdateExtension(extension)
            } finally {
                installJobs.remove(key, job)
            }
        }
        val _ = job.start()
    }
    // RK <--

    // RK --> Update all's form of updateExtension, run on the app scope by ExtensionUpdateRun
    fun updateTask(extension: Extension.Installed): ExtensionUpdateTask? = ExtensionUpdateTask(
        key = extension.pkgName,
        sources = (extension as? Extension.Loaded)?.sources.orEmpty().mapTo(HashSet()) { source ->
            extension.kind.novelSourceId(source.id)?.let(SourceKey::Novel) ?: SourceKey.Manga(source.id)
        },
        install = { onStep ->
            removeDownloadState(extension)
            extensionManager.updateExtension(extension).onEach(onStep).firstOrNull { it.isCompleted() }
                ?: InstallStep.Idle
        },
        // A download already handed to the system installer is queued there, outside this coroutine.
        cancel = { extensionManager.cancelInstallUpdateExtension(extension) },
    ).takeUnless { installJobs.containsKey(it.key) }
    // RK <--

    fun cancelInstallUpdateExtension(extension: Extension) {
        // RK -->
        if (updateRun.cancel(extension.pkgName)) return
        val job = installJobs[extension.pkgName]
        if (job != null) {
            job.cancel(StandaloneInstallCancelled())
        } else {
            extensionManager.cancelInstallUpdateExtension(extension)
        }
        // RK <--
        removeDownloadState(extension)
    }

    private fun addDownloadState(extension: Extension, installStep: InstallStep) {
        currentDownloads.update { it + Pair(extension.pkgName, installStep) }
    }

    private fun removeDownloadState(extension: Extension) {
        currentDownloads.update { it - extension.pkgName }
    }

    // RK --> the installer reports a terminal value without closing its StateFlow.
    private suspend fun Flow<InstallStep>.collectToInstallUpdate(extension: Extension) {
        var end: InstallStep? = null
        try {
            end = onEach { addDownloadState(extension, it) }.firstOrNull { it.isCompleted() }
        } finally {
            // Retry needs the message, but it must be able to start a new job for this package.
            if (end !is InstallStep.Error) removeDownloadState(extension)
        }
    }
    // RK <--

    fun uninstallExtension(extension: Extension.Installed) {
        extensionManager.uninstallExtension(extension)
    }

    fun findAvailableExtensions() {
        viewModelScope.launchIO {
            isRefreshing.update { true }

            extensionManager.findAvailableExtensions()

            // Fake slower refresh so it doesn't seem like it's not doing anything
            delay(1.seconds)

            isRefreshing.update { false }
        }
    }

    fun trustExtension(extension: Extension.NotLoaded) {
        extensionManager.trust(extension)
    }

    // RK: manual lever to re-scan installed extensions and re-evaluate trust against the current
    // repos, for what the automatic re-scan misses (see ExtensionManager.reloadInstalledExtensions).
    fun reloadInstalledExtensions() {
        extensionManager.reloadInstalledExtensions()
    }
}

object ExtensionUiModel {
    data class Item(
        val extension: Extension,
        val installStep: InstallStep,
    )
}
