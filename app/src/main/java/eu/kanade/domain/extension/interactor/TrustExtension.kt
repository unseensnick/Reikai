package eu.kanade.domain.extension.interactor

import android.content.pm.PackageInfo
import dev.zacsweers.metro.Inject
import eu.kanade.domain.source.service.SourcePreferences
import mihon.domain.extension.model.ExtensionStore
import reikai.domain.extension.signingKeys
import tachiyomi.core.common.preference.getAndSet

@Inject
class TrustExtension(
    // RK: the store repository went with changes(), see below
    private val preferences: SourcePreferences,
) {

    fun isTrusted(pkgInfo: PackageInfo, fingerprints: List<String>, stores: List<ExtensionStore>): Boolean {
        val trustedFingerprints = stores.signingKeys // RK: compare certificate fingerprints in canonical form
        // RK -->
        // Per package and signing key, so an update signed by the same key stays trusted. Mihon's
        // pkg:versionCode:hash entry, kept on the device it was trusted on, counts the same, read by its two ends.
        val pkgName = pkgInfo.packageName
        val hash = fingerprints.last()
        return trustedFingerprints.any { fingerprints.contains(it) } ||
            preferences.trustedExtensions.get().any {
                it.substringBefore(':') == pkgName &&
                    it.substringAfterLast(':') == hash
            }
        // RK <--
    }

    fun trust(pkgName: String, signatureHash: String) { // RK: no versionCode, see isTrusted
        preferences.trustedExtensions.getAndSet { exts ->
            // Remove previously trusted versions
            val removed = exts.filterNot { it.startsWith("$pkgName:") }.toMutableSet()

            removed.also { it += "$pkgName:$signatureHash" } // RK
        }
    }

    fun revokeAll() {
        preferences.trustedExtensions.delete()
    }

    // RK: changes() is ExtensionManager's trust check against the scan (reloadWhenScanStale), since its drop(1)
    // lost a store added while the first scan ran
}
