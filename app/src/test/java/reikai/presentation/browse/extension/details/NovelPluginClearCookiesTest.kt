package reikai.presentation.browse.extension.details

import androidx.lifecycle.ViewModelStore
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.tachiyomi.network.AndroidCookieJar
import eu.kanade.tachiyomi.network.NetworkHelper
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import reikai.domain.novel.LnInstalledPluginMetadata
import reikai.novel.host.LnPluginInfo
import reikai.novel.install.LnPluginHarness
import reikai.presentation.recents.EmittingPreferenceStore
import reikai.util.resetVirtualDispatchers
import reikai.util.virtualDispatchers

/** A plugin's page clears its site's cookies, as an extension's page does, and the site storage holding the same sign-in. */
class NovelPluginClearCookiesTest {

    private val harness = LnPluginHarness(setOf(URL)).also {
        it.prefs.installedPluginMetadata().set(mapOf(URL to LnInstalledPluginMetadata(pluginId = ID)))
        coEvery { it.host.inspectPlugin(any(), any(), any(), any(), any()) } returns
            LnPluginInfo(id = ID, name = ID, site = SITE)
    }

    private val jar = mockk<AndroidCookieJar>(relaxed = true)

    // With no Main the model's scope falls back to the real Default pool, where its state sharing would outlive
    // the test and run into whichever test mocks Dispatchers next.
    private val models = ViewModelStore()

    @BeforeEach
    fun setUp() {
        virtualDispatchers()
    }

    @AfterEach
    fun tearDown() {
        models.clear()
        resetVirtualDispatchers()
    }

    @Test
    fun `clearing cookies drops the plugin site's cookies and the sign-in it captured`() = runTest {
        harness.installer.ensureLoaded()
        val model = NovelPluginDetailsViewModel(
            ID,
            harness.manager,
            mockk(relaxed = true),
            harness.prefs,
            harness.installer,
            backgroundScope,
            mockk<NetworkHelper> { every { cookieJar } returns jar },
            mockk(relaxed = true),
            SourcePreferences(EmittingPreferenceStore()),
            mockk(relaxed = true),
            { harness.host },
        ).also { models.put("details", it) }
        backgroundScope.launch { model.state.collect {} }
        model.state.first { it is NovelPluginDetailsViewModel.State.Success }

        model.clearCookies()

        verify { jar.remove(SITE.toHttpUrl(), any(), any()) }
        verify { harness.host.forgetWebStorage(ID) }
    }

    private companion object {
        const val ID = "novelbin"
        const val URL = "https://repo.test/novelbin.js"
        const val SITE = "https://novelbin.test/"
    }
}
