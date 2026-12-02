package reikai.presentation.browse.extension

import androidx.lifecycle.viewModelScope
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.RegisterExtension
import reikai.data.extension.idleUpdateRun
import reikai.domain.novel.LnInstalledPluginMetadata
import reikai.domain.novel.NovelPreferences
import reikai.domain.source.ReikaiSourcePreferences
import reikai.novel.install.LnPluginInstaller
import reikai.novel.install.LnPluginLoadFailure
import reikai.novel.registry.LnRegistryEntry
import reikai.novel.registry.LnRepoRegistries
import reikai.novel.source.NovelSource
import reikai.novel.source.NovelSourceManager
import reikai.presentation.MainDispatcherExtension
import reikai.presentation.recents.EmittingPreferenceStore
import reikai.util.testAppScope
import java.util.concurrent.atomic.AtomicInteger

/** The plugin manager downloads the repos only while a screen watches it, and once per reason to. */
class LnPluginManagerViewModelTest {

    private val dispatcher = StandardTestDispatcher()
    private val prefs = NovelPreferences(EmittingPreferenceStore())
    private val installer = mockk<LnPluginInstaller>(relaxed = true) {
        every { failures } returns MutableStateFlow(emptyMap())
        coEvery { fetchRepo(REPO) } returns listOf(ENTRY)
        coEvery { fetchRepo(OTHER_REPO) } returns emptyList()
    }
    private val manager = mockk<NovelSourceManager> { every { loadedSources() } returns flowOf(emptyList()) }
    private val registries = LnRepoRegistries(installer, prefs)
    private val appScope = testAppScope()
    private val sourcePreferences = ReikaiSourcePreferences(EmittingPreferenceStore())

    // Every model is tracked: its fetches run on IO under a stop timeout and otherwise outlive the test.
    @JvmField
    @RegisterExtension
    val main = MainDispatcherExtension { dispatcher }

    private fun model() =
        main.track(
            LnPluginManagerViewModel(
                manager,
                installer,
                registries,
                prefs,
                mockk(relaxed = true),
                appScope,
                sourcePreferences,
                idleUpdateRun(),
            ),
        )

    @BeforeEach
    fun setUp() {
        prefs.addedRepoUrls().set(setOf(REPO))
    }

    /** Replaying it would draw "No repos yet" over a repo added while the screen was away. */
    @Test
    fun `a model no screen watched past the stop timeout replays no stale list`() = runTest(dispatcher) {
        val model = model()
        val watching = launch { model.state.collect {} }
        advanceUntilIdle()
        check(model.state.value.hasLoaded)

        watching.cancel()
        advanceUntilIdle()

        model.state.value.hasLoaded shouldBe false
    }

    @Test
    fun `nothing is fetched while no screen watches the model`() = runTest(dispatcher) {
        val _ = model()

        advanceUntilIdle()

        coVerify(exactly = 0) { val _ = installer.fetchRepo(any()) }
    }

    @Test
    fun `a screen watching the model fetches each repo once`() = runTest(dispatcher) {
        val model = model()

        val watching = launch { model.state.collect {} }
        advanceUntilIdle()
        watching.cancel()

        coVerify(exactly = 1) { val _ = installer.fetchRepo(REPO) }
    }

    @Test
    fun `the fetched plugins reach the state`() = runTest(dispatcher) {
        val model = model()

        val watching = launch { model.state.collect {} }
        advanceUntilIdle()
        watching.cancel()

        model.state.value.available shouldBe listOf(ENTRY)
    }

    @Test
    fun `a plugin in a language switched off for novel sources is not offered`() = runTest(dispatcher) {
        // Saved as the code while the registry declares the language by name.
        sourcePreferences.disabledNovelLanguages.set(setOf("en"))
        val model = model()

        val watching = launch { model.state.collect {} }
        advanceUntilIdle()
        watching.cancel()

        model.state.value.available shouldBe emptyList()
    }

    @Test
    fun `changing the added repos fetches the new set`() = runTest(dispatcher) {
        val model = model()
        val watching = launch { model.state.collect {} }
        advanceUntilIdle()

        prefs.addedRepoUrls().set(setOf(OTHER_REPO))
        advanceUntilIdle()
        watching.cancel()

        coVerify(exactly = 1) { val _ = installer.fetchRepo(OTHER_REPO) }
    }

    @Test
    fun `a screen watching the model again downloads nothing more`() = runTest(dispatcher) {
        val model = model()
        launch { model.state.collect {} }.also { advanceUntilIdle() }.cancel()

        val again = launch { model().state.collect {} }
        advanceUntilIdle()
        again.cancel()

        coVerify(exactly = 1) { val _ = installer.fetchRepo(REPO) }
    }

    /** The install runs on the IO dispatcher, so the test joins the jobs it started (see below). */
    @Test
    fun `an install downloads no registry`() = runTest(dispatcher) {
        val model = model()
        val watching = launch { model.state.collect {} }
        advanceUntilIdle()
        val before = model.viewModelScope.coroutineContext.job.children.toSet()

        model.install(ENTRY)
        (model.viewModelScope.coroutineContext.job.children.toSet() - before).joinAll()
        advanceUntilIdle()
        watching.cancel()

        coVerify(exactly = 1) { val _ = installer.fetchRepo(REPO) }
    }

    @Test
    fun `an installed plugin leaves Available`() = runTest(dispatcher) {
        val model = model()
        val watching = launch { model.state.collect {} }
        advanceUntilIdle()

        prefs.installedPluginUrls().set(setOf(ENTRY.url))
        advanceUntilIdle()
        watching.cancel()

        model.state.value.available shouldBe emptyList()
    }

    @Test
    fun `a plugin being installed downloads no registry again`() = runTest(dispatcher) {
        val model = model()
        val watching = launch { model.state.collect {} }
        advanceUntilIdle()

        prefs.installedPluginUrls().set(setOf(ENTRY.url))
        advanceUntilIdle()
        watching.cancel()

        coVerify(exactly = 1) { val _ = installer.fetchRepo(REPO) }
    }

    /** The uninstall runs on the app scope's IO dispatcher, so the test joins the job it started there. */
    @Test
    fun `an uninstall downloads no registry`() = runTest(dispatcher) {
        val model = model()
        val watching = launch { model.state.collect {} }
        advanceUntilIdle()
        val before = appScope.coroutineContext.job.children.toSet()

        model.uninstall(mockk<NovelSource> { every { id } returns ENTRY.id })
        (appScope.coroutineContext.job.children.toSet() - before).joinAll()
        advanceUntilIdle()
        watching.cancel()

        coVerify(exactly = 1) { val _ = installer.fetchRepo(REPO) }
    }

    /**
     * Two installs of one plugin share a temp file, so the second rename threw a spurious error. The
     * installs run on the IO dispatcher, so the test joins the jobs the taps started instead of
     * advancing the scheduler.
     */
    @Test
    fun `a second reinstall while the first runs does not start another install`() = runTest(dispatcher) {
        val installing = CompletableDeferred<Unit>()
        val installs = AtomicInteger()
        coEvery { installer.installFromUrl(any(), any()) } coAnswers {
            installs.incrementAndGet()
            installing.await()
            mockk()
        }
        val model = model()
        val before = model.viewModelScope.coroutineContext.job.children.toSet()

        model.reinstall(FAILURE)
        model.reinstall(FAILURE)
        installing.complete(Unit)
        (model.viewModelScope.coroutineContext.job.children.toSet() - before).joinAll()

        installs.get() shouldBe 1
    }

    /** The registry names the stylesheet only at install, so the record has to keep it for a reinstall. */
    @Test
    fun `installing a plugin keeps the stylesheet its registry names`() = runTest(dispatcher) {
        val metadata = slot<LnInstalledPluginMetadata>()
        coEvery { installer.installFromUrl(any(), capture(metadata)) } returns mockk()
        val model = model()
        val before = model.viewModelScope.coroutineContext.job.children.toSet()

        model.install(ENTRY)
        (model.viewModelScope.coroutineContext.job.children.toSet() - before).joinAll()

        metadata.captured.customCssUrl shouldBe ENTRY.customCSS
    }

    @Test
    fun `reinstalling a plugin fetches the stylesheet its record kept`() = runTest(dispatcher) {
        val metadata = slot<LnInstalledPluginMetadata>()
        coEvery { installer.installFromUrl(any(), capture(metadata)) } returns mockk()
        val model = model()
        val before = model.viewModelScope.coroutineContext.job.children.toSet()

        model.reinstall(FAILURE)
        (model.viewModelScope.coroutineContext.job.children.toSet() - before).joinAll()

        metadata.captured.customCssUrl shouldBe ENTRY.customCSS
    }

    private companion object {
        const val REPO = "https://example.org/plugins.json"
        const val OTHER_REPO = "https://example.net/plugins.json"
        val ENTRY = LnRegistryEntry(
            id = "novelbin",
            name = "NovelBin",
            version = "1.0.0",
            site = "https://novelbin.example",
            lang = "English",
            url = "https://example.org/novelbin.js",
            customCSS = "https://example.org/novelbin.css",
        )
        val FAILURE = LnPluginLoadFailure(
            url = ENTRY.url,
            pluginId = ENTRY.id,
            name = ENTRY.name,
            iconUrl = null,
            lang = null,
            version = ENTRY.version,
            customCssUrl = ENTRY.customCSS,
            reason = LnPluginLoadFailure.Reason.Missing("UnknownHostException: repo.test"),
        )
    }
}
