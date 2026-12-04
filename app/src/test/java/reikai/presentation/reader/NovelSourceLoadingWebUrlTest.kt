package reikai.presentation.reader

import io.kotest.matchers.shouldBe
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import reikai.novel.source.ResolvesUrlWhereItLoads

/**
 * A chapter's page while it loads: an LN plugin's own rule runs where the stalled load runs, so it is not
 * asked and the path rule answers; every other source keeps its own rule.
 */
class NovelSourceLoadingWebUrlTest {

    private class FakePluginSource : FakeNovelSource("plugin", "Plugin"), ResolvesUrlWhereItLoads

    @ParameterizedTest(name = "plugin={0}")
    @CsvSource("true, https://plugin.example/chapter/1", "false, https://own-rule.example/chapter/1")
    fun `a loading chapter's page skips only a plugin's own rule`(plugin: Boolean, expected: String) = runTest {
        val source = if (plugin) FakePluginSource() else FakeNovelSource("plugin", "Plugin")
        source.resolve = { path -> if (plugin) error("waits on the load") else "https://own-rule.example$path" }

        source.loadingWebUrl("/chapter/1", isNovel = false) shouldBe expected
    }
}
