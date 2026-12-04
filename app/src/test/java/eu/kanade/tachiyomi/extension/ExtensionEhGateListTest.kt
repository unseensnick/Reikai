package eu.kanade.tachiyomi.extension

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import eu.kanade.domain.extension.interactor.GetExtensionsByType
import eu.kanade.tachiyomi.extension.model.Extension
import eu.kanade.tachiyomi.extension.util.ExtensionLoader
import exh.source.EH_PACKAGE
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
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import mihon.domain.extension.model.ContentWarning
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import reikai.domain.library.ContentType

/** Built-in EH hides the stock extension's sources, but its pending update still reaches the Extensions list. */
@RunWith(RobolectricTestRunner::class)
class ExtensionEhGateListTest {

    private val scope = CoroutineScope(
        UnconfinedTestDispatcher() + SupervisorJob() + CoroutineExceptionHandler { _, _ -> },
    )

    @Before
    fun setUp() = mockkObject(ExtensionLoader)

    @After
    fun tearDown() {
        scope.cancel()
        unmockkObject(ExtensionLoader)
    }

    @Test
    fun `the stock E-Hentai extension's update is listed while its sources stay hidden`() = runTest {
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
        val manager = ExtensionManager(
            scope = scope,
            context = ApplicationProvider.getApplicationContext<Application>(),
            preferences = mockk(relaxed = true) {
                every { enabledContentWarnings.get() } returns setOf(ContentWarning.SAFE)
                every { applyContentWarningsToInstalled.get() } returns false
                every { enabledLanguages.changes() } returns flowOf(setOf("en"))
            },
            trustExtension = mockk(relaxed = true),
            exhPreferences = mockk(relaxed = true) {
                every { isHentaiEnabled().changes() } returns flowOf(true)
            },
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
        val extensions = GetExtensionsByType(
            preferences = mockk(relaxed = true) {
                every { enabledContentWarnings.get() } returns setOf(ContentWarning.SAFE)
                every { enabledLanguages.changes() } returns flowOf(setOf("en"))
            },
            extensionManager = manager,
            extensionStoreRepository = mockk {
                every { getAllAsFlow() } returns flowOf(emptyList())
            },
            reikaiPreferences = mockk(relaxed = true),
        ).subscribe().first()

        extensions.updates.map { it.pkgName } shouldBe listOf(EH_PACKAGE)
        manager.notLoadedExtensionsFlow.first() shouldBe emptyList()
    }
}
