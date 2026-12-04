package eu.kanade.tachiyomi.extension

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.tachiyomi.extension.model.Extension
import eu.kanade.tachiyomi.extension.util.ExtensionLoader
import exh.source.EH_PACKAGE
import exh.source.ExhPreferences
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import mihon.domain.extension.model.ContentWarning
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import reikai.domain.library.ContentType
import reikai.presentation.recents.EmittingPreferenceStore
import reikai.util.resetVirtualDispatchers
import reikai.util.virtualDispatchers

/** Built-in EH hides the stock extension, so its pending update is not counted, and flipping the switch recounts. */
@RunWith(RobolectricTestRunner::class)
class ExtensionEhGateCountTest {

    private val dispatcher = StandardTestDispatcher()
    private val scope = CoroutineScope(dispatcher + SupervisorJob())
    private val store = EmittingPreferenceStore()
    private val updatesCount = store.getInt("ext_updates_count", -1)
    private val exhPreferences = ExhPreferences(store)

    @Before
    fun setUp() {
        mockkObject(ExtensionLoader)
        coEvery { ExtensionLoader.loadExtensions(any(), any()) } returns listOf(
            Extension.NotLoaded(
                name = "E-Hentai",
                pkgName = EH_PACKAGE,
                versionName = "1",
                versionCode = 1L,
                isShared = true,
                contentWarning = ContentWarning.SAFE,
                signatures = emptyList(),
                kind = Extension.Kind.MANGA,
                hasUpdate = true,
                reason = Extension.NotLoaded.Reason.Untrusted("key"),
            ),
        )
        virtualDispatchers(dispatcher)
    }

    @After
    fun tearDown() {
        scope.cancel()
        resetVirtualDispatchers()
        unmockkObject(ExtensionLoader)
    }

    @Test
    fun `the hidden stock E-Hentai extension's update is not counted`() = runTest(dispatcher) {
        exhPreferences.isHentaiEnabled().set(true)
        val _ = manager()
        advanceUntilIdle()

        updatesCount.get() shouldBe 0
    }

    @Test
    fun `turning built-in EH on drops the stock extension's update from the count`() = runTest(dispatcher) {
        val _ = manager()
        advanceUntilIdle()
        updatesCount.get() shouldBe 1

        exhPreferences.isHentaiEnabled().set(true)
        advanceUntilIdle()

        updatesCount.get() shouldBe 0
    }

    private fun manager() = ExtensionManager(
        scope = scope,
        context = ApplicationProvider.getApplicationContext<Application>(),
        preferences = mockk<SourcePreferences>(relaxed = true) {
            every { enabledContentWarnings.get() } returns emptySet()
            every { applyContentWarningsToInstalled.get() } returns false
            every { extensionUpdatesCount } returns updatesCount
        },
        trustExtension = mockk(relaxed = true),
        exhPreferences = exhPreferences,
        extensionStoreRepository = mockk(relaxed = true) {
            coEvery { getAll() } returns emptyList()
            every { getAllAsFlow() } returns flowOf(emptyList())
        },
        updateExtensionStores = mockk(relaxed = true),
        installer = mockk(relaxed = true),
        extensionUpdateNotifier = mockk(relaxed = true),
        novelPreferences = mockk(relaxed = true),
        reikaiLibraryPreferences = mockk {
            every { shownContent.get() } returns ContentType.ALL
        },
    )
}
