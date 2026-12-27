package eu.kanade.tachiyomi.extension.util

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.lifecycle.withStarted
import dev.zacsweers.metro.Inject
import eu.kanade.domain.base.BasePreferences
import eu.kanade.tachiyomi.extension.installer.Installer
import eu.kanade.tachiyomi.extension.model.Extension
import eu.kanade.tachiyomi.extension.model.InstallStep
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.network.await
import eu.kanade.tachiyomi.util.storage.getUriCompat
import eu.kanade.tachiyomi.util.system.isPackageInstalled
import eu.kanade.tachiyomi.util.system.startActivityOrToast
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import logcat.LogPriority
import mihon.core.metro.AppCoroutineScope
import okhttp3.OkHttpClient
import okhttp3.Request
import reikai.domain.extension.hasSigningKey
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.util.lang.withUIContext
import tachiyomi.core.common.util.system.logcat
import tachiyomi.i18n.MR
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration.Companion.seconds

/**
 * The installer which installs, updates and uninstalls the extensions.
 *
 * @param context The application context.
 */
@Inject
class ExtensionInstaller(
    @AppCoroutineScope private val scope: CoroutineScope,
    private val context: Context,
    basePreferences: BasePreferences,
    networkHelper: NetworkHelper,
) {

    private val activeJobs = ConcurrentHashMap<String, Job>()
    private val activeSteps = ConcurrentHashMap<Long, MutableStateFlow<InstallStep>>()

    // RK --> one Legacy install screen at a time, and the download id of the one that last opened
    private val legacyInstalls = Mutex()
    private val legacyScreenShown = MutableStateFlow<Long?>(null)

    fun onLegacyScreenShown(downloadId: Long) {
        legacyScreenShown.value = downloadId
    }

    // RK <--
    private val extensionInstaller = basePreferences.extensionInstaller

    private val httpClient: OkHttpClient by lazy { networkHelper.client }

    /**
     * Adds the given extension to the downloads queue and returns an observable containing its
     * step in the installation process.
     *
     * @param extension The listing to install, whose apk must be signed with its store's key.
     * @param isUpdateForPrivatelyInstalled If this is an update for a privately installed extension
     */
    fun downloadAndInstall(
        extension: Extension.Available,
        isUpdateForPrivatelyInstalled: Boolean = false,
    ): Flow<InstallStep> {
        // RK --> an update or restore can bypass the available extension row
        if (!ExtensionLoader.supports(extension)) {
            return flowOf(InstallStep.Error(context.stringResource(MR.strings.ext_unsupported_message)))
        }
        // RK <--
        val downloadId = extension.pkgName.hashCode().toLong()
        cancelInstall(extension.pkgName)

        val step = MutableStateFlow<InstallStep>(InstallStep.Pending)
        activeSteps[downloadId] = step

        val job = scope.launch {
            val tmpFile = File(context.cacheDir, "extension_${extension.pkgName}.apk")
            try {
                step.value = InstallStep.Downloading
                val request = Request.Builder().url(extension.apkUrl).build()
                httpClient.newCall(request).await().use { response ->
                    if (!response.isSuccessful) {
                        throw Exception("Failed to download extension")
                    }
                    // Interruptible so cancelInstall stops the body read too
                    runInterruptible {
                        response.body.byteStream().use { input ->
                            tmpFile.outputStream().use { output ->
                                input.copyTo(output)
                            }
                        }
                    }
                }

                // The store's index names the apk, but nothing ties what's served there to the store's key
                // RK: a store with no key has nothing to match; the loader's trust check and, for an update,
                // Android's own signature match on the installed package still apply.
                val packageInfo = ExtensionLoader.getArchivePackageInfo(context, tmpFile)
                    ?.takeIf {
                        !extension.store.hasSigningKey ||
                            extension.store.canonicalSigningKey in ExtensionLoader.getSignatures(it).orEmpty() // RK
                    }
                if (packageInfo == null) {
                    tmpFile.delete()
                    throw Exception("Extension isn't signed with the key of ${extension.store.name}")
                }

                // RK --> an index can be stale even when its signing key matches
                if (!ExtensionLoader.supports(extension, packageInfo)) {
                    val _ = tmpFile.delete()
                    step.value = InstallStep.Error(context.stringResource(MR.strings.ext_unsupported_message))
                    return@launch
                }
                // RK <--

                // RK: before the last cancellation check, so a cancel after it is kept for the installer to drop
                Installer.clearCancel(downloadId)
                ensureActive()
                step.value = InstallStep.Installing
                // RK --> Legacy opens a system screen per install and returns at once, so Update all stacked one
                // screen per extension; each now waits for the one before it to settle. An update to a privately
                // installed extension opens no screen, whatever the setting says
                if (extensionInstaller.get() == BasePreferences.ExtensionInstaller.LEGACY &&
                    !isUpdateForPrivatelyInstalled
                ) {
                    legacyInstalls.withLock {
                        // Android drops an activity start made from the background, so each waits until Reikai is
                        // shown, and one that still never opens fails rather than holding every later install
                        withUIContext { ProcessLifecycleOwner.get().lifecycle.withStarted {} }
                        legacyScreenShown.value = null
                        installApk(downloadId, tmpFile, packageInfo, isUpdateForPrivatelyInstalled)
                        val shown = withTimeoutOrNull(LEGACY_SCREEN_TIMEOUT) {
                            legacyScreenShown.first { it == downloadId }
                        }
                        if (shown == null) {
                            step.value = InstallStep.Error("The install screen did not open")
                        } else {
                            step.first { it.isCompleted() }
                        }
                    }
                } else {
                    installApk(downloadId, tmpFile, packageInfo, isUpdateForPrivatelyInstalled)
                }
                // RK <--
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                // RK --> the error keeps its message, logged at error level (upstream-sync.md)
                logcat(LogPriority.ERROR, e)
                step.value = InstallStep.Error.from(e)
                // RK <--
            }
        }

        activeJobs[extension.pkgName] = job

        return step.asStateFlow()
            .onCompletion {
                activeJobs.remove(extension.pkgName)
                activeSteps.remove(downloadId)
                job.cancel()
            }
    }

    /**
     * Starts an intent to install the extension at the given uri.
     *
     * @param tempFile The file of the extension to install. Delete after use.
     * @param packageInfo The package info already read from [tempFile].
     * @param isUpdateForPrivatelyInstalled If this install is an update for a privately installed extension
     */
    private fun installApk(
        downloadId: Long,
        tempFile: File,
        packageInfo: PackageInfo,
        isUpdateForPrivatelyInstalled: Boolean = false,
    ) {
        if (isUpdateForPrivatelyInstalled) {
            installApkPrivately(downloadId, tempFile, packageInfo)
            return
        }

        when (val installer = extensionInstaller.get()) {
            BasePreferences.ExtensionInstaller.LEGACY -> {
                val intent = Intent(context, ExtensionInstallActivity::class.java)
                    .setDataAndType(tempFile.getUriCompat(context), APK_MIME)
                    .putExtra(EXTRA_DOWNLOAD_ID, downloadId)
                    .setFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)

                context.startActivity(intent)
            }

            BasePreferences.ExtensionInstaller.PRIVATE -> {
                installApkPrivately(downloadId, tempFile, packageInfo)
            }

            else -> {
                val intent = ExtensionInstallService.getIntent(
                    context,
                    downloadId,
                    tempFile.getUriCompat(context),
                    installer,
                )
                ContextCompat.startForegroundService(context, intent)
            }
        }
    }

    private fun installApkPrivately(downloadId: Long, tempFile: File, packageInfo: PackageInfo) {
        try {
            ExtensionLoader.installPrivateExtensionFile(context, tempFile, packageInfo)
            updateInstallStep(downloadId, InstallStep.Installed)
        } catch (e: Exception) {
            // RK --> the error keeps its message, logged at error level (upstream-sync.md)
            logcat(LogPriority.ERROR, e) { "Failed to install extension privately" }
            updateInstallStep(downloadId, InstallStep.Error.from(e))
            // RK <--
        }

        tempFile.delete()
    }

    /**
     * Cancels extension install and remove from download manager and installer.
     */
    fun cancelInstall(pkgName: String) {
        activeJobs.remove(pkgName)?.cancel()
        Installer.cancelInstallQueue(pkgName.hashCode().toLong())
    }

    /**
     * Starts an intent to uninstall the extension by the given package name.
     *
     * @param pkgName The package name of the extension to uninstall
     */
    fun uninstallApk(pkgName: String) {
        if (context.isPackageInstalled(pkgName)) {
            @Suppress("DEPRECATION")
            val intent = Intent(Intent.ACTION_UNINSTALL_PACKAGE, "package:$pkgName".toUri())
                .setFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivityOrToast(intent)
        } else {
            ExtensionLoader.uninstallPrivateExtension(context, pkgName)
            ExtensionInstallReceiver.notifyRemoved(context, pkgName)
        }
    }

    /**
     * Sets the step of the installation of an extension.
     *
     * @param downloadId The id of the download.
     * @param step New install step.
     */
    fun updateInstallStep(downloadId: Long, step: InstallStep) {
        activeSteps[downloadId]?.let { it.value = step }
    }

    companion object {
        const val APK_MIME = "application/vnd.android.package-archive"
        const val EXTRA_DOWNLOAD_ID = "ExtensionInstaller.extra.DOWNLOAD_ID"

        // RK: how long a started Legacy install screen may take to open before its install fails
        private val LEGACY_SCREEN_TIMEOUT = 10.seconds
    }
}
