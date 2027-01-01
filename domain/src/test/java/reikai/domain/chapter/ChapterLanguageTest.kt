package reikai.domain.chapter

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class ChapterLanguageTest {
    @Test
    fun `unknown and multilingual sources provide no language evidence`() {
        for (label in listOf(null, "", " ", "und", "unknown", "ALL", " Multi ", "mul", "other", "zxx")) {
            val source = ChapterLanguage(label)
            source.code shouldBe null
            source.resolve(ChapterMatch.Empty) shouldBe ChapterMatch.Empty
            source.resolve(ChapterMatch(language = label)) shouldBe ChapterMatch.Empty
        }
    }

    @Test
    fun `the source only fills a missing language and preserves other release facts`() {
        val source = ChapterLanguage(" PT_br ")
        val release = ChapterMatch(exactNumber = "2a", volume = "4", corrected = true)
        val translated = release.copy(language = "fr")

        source.code shouldBe "pt-br"
        source.resolve(ChapterMatch.Empty).language shouldBe "pt-br"
        source.resolve(release) shouldBe release.copy(language = "pt-br")
        source.resolve(release.copy(language = "all")) shouldBe release.copy(language = "pt-br")
        source.resolve(translated) shouldBe translated
    }

    /** Extensions can label one chapter "all", which then matched no chapter of any language. */
    @Test
    fun `a chapter labelled with no one language fits any`() {
        val labels = listOf("all", "und", "jp").map {
            ChapterPosition("/a", "Chapter 1", 1.0, match = ChapterMatch(language = it))
        }
        val japanese = ChapterPosition("/b", "Chapter 1", 1.0, match = ChapterMatch(language = "ja"))

        labels.map { it.sameInstallment(japanese) } shouldBe listOf(true, true, true)
    }

    @Test
    fun `both names for Japanese are one language`() {
        ChapterLanguage("jp").code shouldBe ChapterLanguage("ja").code
    }
}
