package eu.kanade.tachiyomi.extension

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.FeatureInfo
import android.content.pm.PackageInfo
import android.os.Bundle
import androidx.test.core.app.ApplicationProvider
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.tachiyomi.extension.model.Extension
import eu.kanade.tachiyomi.extension.model.Extension.Kind
import eu.kanade.tachiyomi.extension.model.Extension.NotLoaded.Reason
import eu.kanade.tachiyomi.extension.model.InstallStep
import eu.kanade.tachiyomi.extension.util.ExtensionInstaller
import eu.kanade.tachiyomi.extension.util.ExtensionLoader
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.single
import kotlinx.coroutines.test.runTest
import mihon.app.di.AppGraph
import mihon.core.metro.GraphProvider
import mihon.domain.extension.model.ContentWarning
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import tachiyomi.core.common.preference.InMemoryPreferenceStore

@RunWith(ParameterizedRobolectricTestRunner::class)
class ExtensionLibraryVersionTest(
    private val kind: Kind,
    private val version: String,
    private val declared: Float?,
    private val expected: Double,
    private val reason: Reason,
) {

    /** Without a signature a compatible package must reach the trust check and stop there. */
    @Test
    fun `the loader reads old manifests and rejects incompatible packages before loading code`() = runTest {
        val info = PackageInfo().apply {
            packageName = "test.extension"
            versionName = version
            reqFeatures = arrayOf(FeatureInfo().apply { name = kind.manifestKey })
            applicationInfo = ApplicationInfo().apply {
                metaData = Bundle().apply {
                    putInt("${kind.metadataPrefix}.nsfw", 1)
                    declared?.let { putFloat("tachiyomix.extensionLib", it) }
                }
            }
        }
        val graph = mockk<AppGraph> {
            every { sourcePreferences } returns SourcePreferences(InMemoryPreferenceStore())
            every { trustExtension } returns mockk()
            every { extensionStoreRepository } returns mockk { coEvery { getAll() } returns emptyList() }
        }
        val app = mockk<Context>(moreInterfaces = arrayOf(GraphProvider::class))
        every { (app as GraphProvider<*>).graph } returns graph
        val context = mockk<Context> {
            every { applicationContext } returns app
            every { filesDir } returns ApplicationProvider.getApplicationContext<Context>().filesDir
            every { packageManager } returns mockk {
                every { getPackageInfo(info.packageName, any<Int>()) } returns info
                every { getApplicationLabel(any()) } returns "Tachiyomi: Sample"
            }
        }

        val result = ExtensionLoader.loadExtensionFromPkgName(context, info.packageName) as Extension.NotLoaded
        result.kind shouldBe kind
        result.name shouldBe "Sample"
        result.contentWarning shouldBe ContentWarning.NSFW
        result.libVersion shouldBe expected
        result.reason shouldBe reason

        val listing = mockk<Extension.Available> {
            every { this@mockk.kind } returns this@ExtensionLibraryVersionTest.kind
            every { pkgName } returns info.packageName
            every { libVersion } returns if (this@ExtensionLibraryVersionTest.kind == Kind.IREADER) 2.0 else 1.6
        }
        ExtensionLoader.supports(listing) shouldBe true
        ExtensionLoader.supports(listing, info) shouldBe (reason == Reason.Unsigned)
        every { listing.pkgName } returns "other.package"
        ExtensionLoader.supports(listing, info) shouldBe false

        if (reason == Reason.UnsupportedLibVersion) {
            every { listing.libVersion } returns expected
            val installer = ExtensionInstaller(
                backgroundScope,
                ApplicationProvider.getApplicationContext(),
                mockk(relaxed = true),
                mockk(),
            )
            val step = installer.downloadAndInstall(listing, isUpdateForPrivatelyInstalled = true).single()
            (step is InstallStep.Error) shouldBe true
        }
    }

    companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0} {1} manifest {2}")
        fun cases() = listOf(
            arrayOf(Kind.MANGA, "1.4.1", null, 1.4, Reason.Unsigned),
            arrayOf(Kind.TACHIYOMI_NOVEL, "1.4.7", null, 1.4, Reason.Unsigned),
            arrayOf(Kind.MANGA, "1.6.1", null, 1.6, Reason.Unsigned),
            arrayOf(Kind.TACHIYOMI_NOVEL, "1.5.1", 1.6f, 1.6, Reason.Unsigned),
            arrayOf(Kind.MANGA, "1.4.1", 1.5f, 1.5, Reason.UnsupportedLibVersion),
            arrayOf(Kind.IREADER, "1.4.1", null, 1.4, Reason.UnsupportedLibVersion),
            arrayOf(Kind.IREADER, "2.0.1", null, 2.0, Reason.Unsigned),
        )
    }
}
