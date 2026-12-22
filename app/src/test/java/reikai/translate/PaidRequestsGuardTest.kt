package reikai.translate

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import java.io.File

/**
 * An engine's own request is reached only past the cache, the claims, the judge and the spend record. The compiler's
 * opt-in makes every caller name [reikai.translate.engine.EngineTransport], but any file may; this holds which do.
 */
class PaidRequestsGuardTest {

    // The service, its image questions, and Settings' test taps, which ask the engine itself once and keep nothing
    private val allowed = setOf("PaidRequests.kt", "GatedImages.kt", "SettingsTranslationScreen.kt")

    @Test
    fun `only the paid request path opts in to an engine's own request`() {
        val root = File("src/main/java")
        root.isDirectory shouldBe true

        val optedIn = root.walkTopDown().filter { it.isFile && it.extension == "kt" }
            .filter { optsIn(it.readText()) }
            .map { it.name }.toSet()

        optedIn shouldBe allowed
    }

    // A compiler argument would opt every file in at once, past the list above
    @Test
    fun `no build file opts the module in as a whole`() {
        val builds = File(".").walkTopDown().filter { it.isFile && it.extension == "kts" }

        builds.filter { it.readText().contains("EngineTransport") }.map { it.path }.toList() shouldBe emptyList()
    }

    // Every way Kotlin spells an opt-in: qualified, among other markers, across lines, by an import alias
    @ParameterizedTest(name = "{0}")
    @CsvSource(
        delimiter = '|',
        value = [
            "file-wide | @file:OptIn(EngineTransport::class) | true",
            "qualified | @OptIn(reikai.translate.engine.EngineTransport::class) | true",
            "among others | @OptIn(ExperimentalA::class, EngineTransport::class) | true",
            "across lines | @OptIn(\\n    EngineTransport::class,\\n) | true",
            "by an alias | import reikai.translate.engine.EngineTransport as Raw\\n@OptIn(Raw::class) | true",
            "the marker itself, which passes the opt-in on | @EngineTransport override fun x() = 1 | false",
            "another marker | @OptIn(ExperimentalEngineTransport::class) | false",
        ],
    )
    fun `an opt-in is found however it is written`(case: String, source: String, found: Boolean) {
        optsIn(source.replace("\\n", "\n")) shouldBe found
    }

    private fun optsIn(source: String): Boolean {
        val aliases = Regex("""import\s+reikai\.translate\.engine\.EngineTransport\s+as\s+(\w+)""")
            .findAll(source).map { it.groupValues[1] }.toSet() + "EngineTransport"
        return Regex("""OptIn\s*\(([^)]*)\)""").findAll(source).any { optIn ->
            optIn.groupValues[1].split(",").map { it.trim().removeSuffix("::class").substringAfterLast('.') }
                .any { it in aliases }
        }
    }
}
