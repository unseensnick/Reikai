package exh.md

import exh.md.service.MangaDexService
import exh.md.utils.MdLang
import exh.md.utils.MdUtil
import exh.source.MANGADEX_IDS
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.security.MessageDigest

class MangaDexAllLanguagesTest {

    private val altTitles = listOf(
        mapOf("en" to "Hello"),
        mapOf("ja-ro" to "Konnichiwa"),
        mapOf("fr" to "Bonjour"),
    )

    @Test
    @DisplayName("the all-languages extension maps to its own code, so its preference keys end in _all")
    fun allMapsToItsOwnCode() {
        MdLang.fromExt("all")?.lang shouldBe "all"
    }

    @Test
    @DisplayName("the all-languages aggregate sends no translated-language filter")
    fun allAggregateHasNoLanguageFilter() {
        MangaDexService.aggregateUrl("abc", "all").queryParameterValues("translatedLanguage[]") shouldBe emptyList()
    }

    @Test
    @DisplayName("a per-language aggregate still filters to its language")
    fun perLanguageAggregateFilters() {
        MangaDexService.aggregateUrl("abc", "en").queryParameterValues("translatedLanguage[]") shouldBe listOf("en")
    }

    @Test
    @DisplayName("the all-languages source keeps every alternative title")
    fun allKeepsEveryAltTitle() {
        MdUtil.altTitleEntries(altTitles, "all", "ja") shouldBe
            listOf("en" to "Hello", "ja-ro" to "Konnichiwa", "fr" to "Bonjour")
    }

    @Test
    @DisplayName("a per-language source keeps its own and the romanized original alternative titles")
    fun perLanguageKeepsOwnAndRomanized() {
        MdUtil.altTitleEntries(altTitles, "en", "ja") shouldBe listOf("en" to "Hello", "ja-ro" to "Konnichiwa")
    }

    @Test
    @DisplayName("the all-languages description labels each alternative title with its language")
    fun allLabelsDescriptionTitles() {
        MdUtil.descriptionAltTitles(listOf("en" to "Hello", "fr" to "Bonjour"), "all") shouldBe
            listOf("[en] Hello", "[fr] Bonjour")
    }

    @Test
    @DisplayName("a per-language description lists alternative titles unlabelled")
    fun perLanguageDescriptionUnlabelled() {
        MdUtil.descriptionAltTitles(listOf("en" to "Hello"), "en") shouldBe listOf("Hello")
    }

    /** Every language the extension ships: a missing one reads as English and as an adult gallery. */
    @ParameterizedTest
    @ValueSource(
        strings = [
            "all", "af", "sq", "ar", "az", "eu", "be", "bn", "bg", "my", "ca", "zh-Hans", "zh-Hant",
            "cv", "hr", "cs", "da", "nl", "en", "eo", "et", "fil", "fi", "fr", "ka", "de", "el", "he",
            "hi", "hu", "ga", "id", "it", "ja", "jv", "kk", "ko", "la", "lt", "ms", "mn", "ne", "no",
            "fa", "pl", "pt-BR", "pt", "ro", "ru", "sr", "sk", "es-419", "es", "sv", "ta", "te", "th",
            "tr", "uk", "ur", "uz", "vi",
        ],
    )
    fun `every extension language maps to a MangaDex language and id`(extLang: String) {
        MdLang.fromExt(extLang) shouldNotBe null
        MANGADEX_IDS shouldContain sourceId(extLang)
    }

    // The extension's source id: the first 8 bytes of md5("mangadex/<lang>/1"), sign bit cleared.
    private fun sourceId(lang: String): Long {
        val bytes = MessageDigest.getInstance("MD5").digest("mangadex/$lang/1".toByteArray())
        return (0..7).fold(0L) { id, i -> id shl 8 or (bytes[i].toLong() and 0xff) } and Long.MAX_VALUE
    }
}
