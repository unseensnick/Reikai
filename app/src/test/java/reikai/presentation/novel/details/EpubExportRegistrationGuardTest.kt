package reikai.presentation.novel.details

import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.ints.shouldBeLessThan
import org.junit.jupiter.api.Test
import java.io.File

/**
 * The page registers its EPUB picker before it can return early while loading: the answer to a picker opened
 * before the process died reaches a rebuilt page that has not loaded yet, and a registration below the return
 * would drop it. Composing NovelScreen needs the app graph, so this reads the source instead.
 */
class EpubExportRegistrationGuardTest {

    @Test
    fun `the EPUB picker is registered above the loading return`() {
        // Unit tests run from the module directory, so the source tree resolves relative to it.
        val lines = File("src/main/java/reikai/presentation/novel/details/NovelScreen.kt").readLines()
        val registered = lines.indexOfFirst { "rememberEpubExport(" in it }
        val earlyReturn = lines.indexOfFirst { it.trim() == "if (loaded == null) {" }

        registered shouldBeGreaterThan -1
        registered shouldBeLessThan earlyReturn
    }
}
