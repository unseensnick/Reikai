package reikai.novel.install

import io.kotest.matchers.string.shouldContain
import io.mockk.coEvery
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import reikai.domain.novel.LnInstalledPluginMetadata
import reikai.novel.host.LnPluginException

class LnPluginCrashLogTest {

    // Loading a plugin handles nothing the user reads, so its entry says as much as a manga extension's
    /** The crash screen's process has loaded nothing, so it has no failure to list until it loads. */
    @Test
    fun `a crash log lists a plugin that fails to load in a process that never loaded the plugins`() = runTest {
        val url = "https://repo.test/broken.js"
        val harness = LnPluginHarness(setOf(url))
        val metadata = LnInstalledPluginMetadata(pluginId = "broken-id", version = "1.2.3")
        harness.prefs.installedPluginMetadata().set(mapOf(url to metadata))
        coEvery { harness.host.inspectPlugin(any(), any(), any(), any(), any()) } throws
            LnPluginException("could not start broken-id", IllegalArgumentException("fetch is not defined"))

        val entries = novelPluginCrashLogEntries(harness.installer)

        val entry = entries.single()
        entry shouldContain "- broken (novel plugin)"
        entry shouldContain "Installed: 1.2.3"
        entry shouldContain "Failed (IllegalArgumentException: fetch is not defined)"
        entry shouldContain "LnPluginException: could not start broken-id"
    }
}
