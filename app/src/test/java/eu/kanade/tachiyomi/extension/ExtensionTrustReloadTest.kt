package eu.kanade.tachiyomi.extension

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import eu.kanade.tachiyomi.extension.model.Extension
import eu.kanade.tachiyomi.extension.util.ExtensionLoader
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.withTimeout
import mihon.domain.extension.model.ContentWarning
import mihon.domain.extension.model.ExtensionStore
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import reikai.presentation.recents.EmittingPreferenceStore
import tachiyomi.core.common.preference.Preference

/** A store added while the first installed scan runs is already current when the trust check subscribes. */
@RunWith(RobolectricTestRunner::class)
class ExtensionTrustReloadTest {

    private val scope = CoroutineScope(
        UnconfinedTestDispatcher() + SupervisorJob() + CoroutineExceptionHandler { _, _ -> },
    )
    private val store = ExtensionStore(
        indexUrl = "https://repo/index.min.json",
        name = "Repo",
        badgeLabel = "",
        signingKey = "key",
        contact = ExtensionStore.Contact(website = "", discord = null),
        isLegacy = false,
        extensionListUrl = null,
        iconUrl = null,
    )

    @Before
    fun setUp() {
        mockkObject(ExtensionLoader)
        coEvery { ExtensionLoader.loadExtensions(any(), any()) } returnsMany
            listOf(listOf(untrusted()), listOf(loaded()))
    }

    @After
    fun tearDown() {
        scope.cancel()
        unmockkObject(ExtensionLoader)
    }

    @Test
    fun `an extension is trusted once the scan after its store was added is out`() = runBlocking<Unit> {
        val trusted: Preference<Set<String>> = EmittingPreferenceStore().getStringSet("trusted", emptySet())
        val manager = ExtensionManager(
            scope = scope,
            context = ApplicationProvider.getApplicationContext<Application>(),
            preferences = mockk(relaxed = true) {
                every { enabledContentWarnings.get() } returns emptySet()
                every { applyContentWarningsToInstalled.get() } returns false
                every { trustedExtensions } returns trusted
            },
            trustExtension = mockk(relaxed = true),
            exhPreferences = mockk(relaxed = true) {
                every { isHentaiEnabled() } returns EmittingPreferenceStore().getBoolean("hentai", false)
            },
            extensionStoreRepository = mockk(relaxed = true) {
                // The first scan reads no stores; by the time it lands the store has been added.
                coEvery { getAll() } returnsMany listOf(emptyList(), listOf(store))
                every { getAllAsFlow() } returns MutableStateFlow(listOf(store))
            },
            updateExtensionStores = mockk(relaxed = true),
            installer = mockk(relaxed = true),
            extensionUpdateNotifier = mockk(relaxed = true),
            novelPreferences = mockk(relaxed = true),
            reikaiLibraryPreferences = mockk(relaxed = true),
        )

        withTimeout(5_000) {
            manager.loadedExtensionsFlow.first { it.isNotEmpty() }.map { it.pkgName } shouldBe listOf(PKG)
            manager.notLoadedExtensionsFlow.first { it.isEmpty() } shouldBe emptyList()
        }
    }

    private fun loaded() = Extension.Loaded(
        name = "Extension",
        pkgName = PKG,
        versionName = "1.4.1",
        versionCode = 1L,
        libVersion = 1.4,
        lang = "en",
        contentWarning = ContentWarning.SAFE,
        isShared = true,
        signatures = listOf("key"),
        kind = Extension.Kind.MANGA,
        pkgFactory = null,
        sources = emptyList(),
    )

    private fun untrusted() = Extension.NotLoaded(
        name = "Extension",
        pkgName = PKG,
        versionName = "1.4.1",
        versionCode = 1L,
        isShared = true,
        contentWarning = ContentWarning.SAFE,
        signatures = listOf("key"),
        kind = Extension.Kind.MANGA,
        reason = Extension.NotLoaded.Reason.Untrusted("key"),
    )

    private companion object {
        const val PKG = "eu.kanade.tachiyomi.extension.en.example"
    }
}
