package reikai.presentation.details

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import reikai.domain.entry.SourceDetails
import tachiyomi.domain.manga.model.ExternalLink
import tachiyomi.domain.manga.model.ExtraInfo
import tachiyomi.domain.manga.model.MangaRating
import tachiyomi.domain.manga.model.MangaStats
import java.util.Locale

class SourceFactsTest {

    @Test
    fun `the rating, counts, extra details and links each keep their place`() {
        SourceDetails(
            rating = MangaRating(87, 1200),
            stats = MangaStats(views = 5000, likes = 6, followers = 9),
            extraInfo = listOf(ExtraInfo("Final chapter", "12"), ExtraInfo("Empty", " ")),
            externalLinks = listOf(ExternalLink("Shop", "https://example.com/a (b)", "en")),
        ).factsMarkdown(Locale.US) shouldBe """
            ★ 8.7 (1,200) • 👁 5,000 • ♥ 6 • 🔖 9

            **Final chapter:** 12

            [Shop](https://example.com/a%20%28b%29)
        """.trimIndent()
    }

    @Test
    fun `a source's text cannot format the page or open another app`() {
        SourceDetails(
            extraInfo = listOf(ExtraInfo("[a](b)", "**x**\n# y")),
            externalLinks = listOf(ExternalLink("Bad", "intent://x"), ExternalLink("Js", "javascript:x")),
        ).factsMarkdown(Locale.US) shouldBe """**\[a\](b):** \*\*x\*\* \# y"""
    }

    @Test
    fun `a source that tells nothing adds nothing`() {
        SourceDetails(altTitles = listOf("Other")).factsMarkdown() shouldBe null
    }
}
