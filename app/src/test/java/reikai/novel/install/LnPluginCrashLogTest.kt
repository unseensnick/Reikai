package reikai.novel.install

import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.mockk.coEvery
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import reikai.domain.novel.LnInstalledPluginMetadata
import reikai.novel.host.LnPluginException
import reikai.novel.host.pluginLogId

class LnPluginCrashLogTest {

    /** The crash screen's process has loaded nothing, so it has no failure to list until it loads. */
    @Test
    fun `a crash log lists a plugin that fails to load in a process that never loaded the plugins`() = runTest {
        val url = "https://private-site/private-script.js"
        val harness = LnPluginHarness(setOf(url))
        val metadata = LnInstalledPluginMetadata(pluginId = "private-id", version = "private-version")
        harness.prefs.installedPluginMetadata().set(mapOf(url to metadata))
        coEvery { harness.host.inspectPlugin(any(), any(), any(), any(), any()) } throws
            LnPluginException("private-message", IllegalArgumentException("private-cause"))

        val entries = novelPluginCrashLogEntries(harness.installer)

        val entry = entries.single()
        entry shouldContain "plugin=${pluginLogId("private-id")}"
        entry shouldContain "LnPluginException"
        entry shouldContain "IllegalArgumentException"
        entry shouldNotContain "private-"
    }
}
