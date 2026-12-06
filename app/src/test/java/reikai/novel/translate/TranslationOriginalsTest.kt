package reikai.novel.translate

import io.kotest.matchers.shouldBe
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource

/** Each original put before its translation, as export's Both and the reader's bilingual view show them. */
class TranslationOriginalsTest {

    @ParameterizedTest(name = "{0}")
    @MethodSource("layouts")
    fun `each translation follows its original in the same block, marked as the translation`(
        use: String,
        originalClass: String?,
        original: String,
    ) {
        val translated = """<p><span data-rk-src="0">He ran.</span></p><p>Untouched</p>"""

        TranslationSegments.withOriginals(translated, listOf("그는 <b>뛰었다</b>."), originalClass) shouldBe
            "<p>$original<br><span data-rk-src=\"0\" class=\"rk-translation\">He ran.</span></p><p>Untouched</p>"
    }

    companion object {
        @JvmStatic
        fun layouts() = listOf(
            Arguments.of("export", null, "그는 <b>뛰었다</b>."),
            Arguments.of("reader", "rk-original", "<span class=\"rk-original\">그는 <b>뛰었다</b>.</span>"),
        )
    }
}
