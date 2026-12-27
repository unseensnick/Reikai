package reikai.novel.source

import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import reikai.domain.novel.LnInstalledPluginMetadata
import reikai.novel.host.LnPluginException
import reikai.novel.install.LnPluginHarness

/**
 * A lookup awaits one first load, as Mihon's source manager awaits its first extension scan. Only a
 * novel screen opening, or an update or download run starting, retries a plugin that failed, once its
 * wait is up, so a broken plugin costs one load a minute rather than one per novel or chapter.
 */
class NovelSourceLookupTest {

    private var loads = 0

    private val harness = LnPluginHarness(setOf(URL))
    private val manager = harness.manager

    private fun failEveryLoad() {
        coEvery { harness.host.inspectPlugin(any(), any(), any(), any(), any()) } answers {
            loads++
            throw LnPluginException("broken plugin")
        }
    }

    @Test
    fun `lookups after a failed first load do not load the plugin again`() = runTest {
        failEveryLoad()

        val _ = manager.get("broken")
        val _ = manager.get("broken")

        loads shouldBe 1
    }

    // Taken for gone, its chapters would be paid for at another source. One that failed with no record of its id may be any
    @ParameterizedTest(name = "recorded as {0}, uninstalled {1}: {2} is installed {3}")
    @CsvSource(
        "broken, false, broken, true",
        "broken, false, other, false",
        "broken, true, broken, false",
        ", false, other, true",
    )
    fun `a plugin that failed to load is installed until it is uninstalled`(
        recorded: String?,
        uninstalled: Boolean,
        id: String,
        installed: Boolean,
    ) = runTest {
        failEveryLoad()
        recorded?.let { harness.prefs.installedPluginMetadata().set(mapOf(URL to LnInstalledPluginMetadata(it))) }
        if (uninstalled) harness.installer.uninstall("broken")

        manager.hasInstalled(id) shouldBe installed
    }

    // It was loaded from another address than the one that fails, so it is gone rather than perhaps that one
    @Test
    fun `a removed plugin is not taken for another that failed with no record of its id`() = runTest {
        coEvery { harness.host.inspectPlugin(any(), any(), any(), any(), any()) } returns
            LnPluginHarness.info("removed")
        manager.ensureLoaded()
        harness.installer.uninstall("removed")
        failEveryLoad()
        harness.prefs.installedPluginUrls().set(setOf("https://repo.test/other.js"))
        manager.ensureLoaded()

        manager.hasInstalled("removed") to manager.hasInstalled("never seen") shouldBe (false to true)
    }

    // Its record of the id lost, the plugin that failed is still the one loaded from that address
    @Test
    fun `a plugin that fails after it loaded is still installed without a record of its id`() = runTest {
        coEvery { harness.host.inspectPlugin(any(), any(), any(), any(), any()) } returns LnPluginHarness.info("broken")
        manager.ensureLoaded()
        manager.unregister("broken")
        harness.prefs.installedPluginMetadata().set(emptyMap())
        failEveryLoad()
        harness.installer.loadInstalled()

        manager.hasInstalled("broken") shouldBe true
    }

    @Test
    fun `a screen opening a minute later retries a plugin whose first load failed`() = runTest {
        failEveryLoad()

        var clock = 0L
        harness.installer.now = { clock }
        val _ = manager.get("broken")
        clock += 60_000L

        manager.ensureLoaded()

        loads shouldBe 2
    }

    /** The raw registry starts empty, which a screen showing install state reads as every plugin missing. */
    @Test
    fun `the loaded sources hold the installed plugins from their first emission`() = runTest {
        coEvery { harness.host.inspectPlugin(any(), any(), any(), any(), any()) } returns LnPluginHarness.info("broken")

        manager.loadedSources().first().map { it.id } shouldBe listOf("broken")
    }

    private companion object {
        const val URL = "https://repo.test/broken.js"
    }
}
