package reikai.novel.export

import io.kotest.matchers.shouldBe
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import reikai.translate.Payees

/** A translated export pays only an engine the user said yes to. */
class ExportMayPayTest {

    @ParameterizedTest(name = "{0}")
    @MethodSource("cases")
    fun `an export pays only the engine it asked about`(case: String, needed: String?, asked: String?, pays: Boolean) {
        exportMayPay(needed?.let(::Payees), asked?.let(::Payees)) shouldBe pays
    }

    companion object {
        @JvmStatic
        fun cases() = listOf(
            Arguments.of("no engine bills", null, null, true),
            Arguments.of("the engine asked about", "OpenAI", "OpenAI", true),
            Arguments.of("a paid engine nobody asked about", "OpenAI", null, false),
            Arguments.of("switched to another paid engine while waiting", "DeepL", "OpenAI", false),
        )
    }
}
