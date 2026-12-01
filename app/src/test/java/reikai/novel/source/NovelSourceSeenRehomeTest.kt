package reikai.novel.source

import eu.kanade.tachiyomi.extension.ExtensionManager
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import reikai.domain.novel.LnSourceIdentity
import reikai.domain.novel.NovelPreferences
import reikai.presentation.recents.EmittingPreferenceStore
import reikai.util.testAppScope

/** A source the seen record lacked can name download folders the re-home left for want of its label. */
class NovelSourceSeenRehomeTest {

    @ParameterizedTest(name = "seeing {0} makes {1} marks")
    @CsvSource("new, 1", "known, 0")
    fun `only a source first seen owes the download re-home`(source: String, marks: Int) = runTest {
        val prefs = NovelPreferences(EmittingPreferenceStore()).apply {
            seenNovelSources().set(mapOf("known" to LnSourceIdentity(name = "Known")))
        }
        val manager = NovelSourceManager(
            scope = testAppScope(),
            installer = { error("loaded the plugins") },
            extensionManager = mockk<ExtensionManager> {
                every { loadedNovelExtensionsFlow } returns flowOf(emptyList())
            },
            prefs = prefs,
        )

        manager.rememberSeen(mapOf(source to LnSourceIdentity(name = "Renamed")))

        prefs.novelDownloadRehomeMarks().get() shouldBe marks
    }
}
