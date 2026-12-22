package reikai.translate

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.io.File

/** An engine's own request is reached only past the cache, the claims, the judge and the spend record. */
class PaidRequestsGuardTest {

    // The service, its image questions, and Settings' test taps, which ask the engine itself once and keep nothing
    private val allowed = setOf("PaidRequests.kt", "GatedImages.kt", "SettingsTranslationScreen.kt")

    @Test
    fun `only the paid request path opts in to an engine's own request`() {
        val root = File("src/main/java")
        root.isDirectory shouldBe true

        val optedIn = root.walkTopDown().filter { it.isFile && it.extension == "kt" }
            .filter { it.readText().contains("OptIn(EngineTransport::class)") }
            .map { it.name }.toSet()

        optedIn shouldBe allowed
    }
}
