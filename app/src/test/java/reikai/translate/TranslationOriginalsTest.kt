package reikai.translate

import io.kotest.matchers.shouldBe
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import org.junit.jupiter.params.provider.ValueSource
import java.util.Locale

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

    // A link inside a link is taken apart by the sanitiser, which would leave the translation outside its own
    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = ["a", "i"])
    fun `an original stands inside the element that wraps its whole stretch, not in a second one`(tag: String) {
        val rebuilt = TranslationSegments.ofHtml(
            "<p><$tag>가</$tag></p>",
            Locale.KOREAN,
        ).rebuild(mapOf("가" to "A"), "en")

        TranslationSegments.withOriginals(rebuilt.html, rebuilt.originals) shouldBe
            "<p><$tag>가<br><span data-rk-src=\"0\" class=\"rk-translation\">A</span></$tag></p>"
    }

    companion object {
        @JvmStatic
        fun layouts() = listOf(
            Arguments.of("export", null, "그는 <b>뛰었다</b>."),
            Arguments.of("reader", "rk-original", "<span class=\"rk-original\">그는 <b>뛰었다</b>.</span>"),
        )
    }
}
