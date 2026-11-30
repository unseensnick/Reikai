package reikai.novel.content

import io.kotest.matchers.shouldBe
import org.jsoup.Jsoup
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource

/** A srcset is split as a browser splits it, so the text reader and a download pick the picture it would. */
class NovelImageSourcesTest {

    @Test
    fun `an address ending in a comma ends its candidate there`() {
        NovelImageSources.parseSrcset("a.jpg, b.jpg 2x") shouldBe listOf("a.jpg" to "", "b.jpg" to "2x")
    }

    @Test
    fun `the picked candidate keeps a comma inside its address`() {
        val img = Jsoup.parseBodyFragment(
            """<img srcset="https://cdn.example/w_400,h_1/a.jpg 400w, https://cdn.example/w_800,h_1/b.jpg 800w">""",
        ).selectFirst("img")!!

        NovelImageSources.srcsetCandidate(img, targetWidth = 500) shouldBe "https://cdn.example/w_800,h_1/b.jpg"
    }

    /** The reader cannot decode AVIF or SVG, so a picture offering one first must fall through to the next. */
    @Test
    fun `a picture skips a source in a format the reader cannot decode`() {
        val doc = Jsoup.parseBodyFragment(
            """<picture><source type="image/avif" srcset="a.avif"><source type="image/webp" srcset="a.webp"></picture>""",
        )

        NovelImageSources.unwrapPictures(doc)

        doc.selectFirst("img")!!.attr("srcset") shouldBe "a.webp"
    }

    /** A lazy loader's script never runs in either reader, so its real address is put where they look. */
    @ParameterizedTest(name = "{0}")
    @MethodSource("lazyPictures")
    fun `a lazy-loaded picture shows its real address`(
        name: String,
        html: String,
        attribute: String,
        expected: String,
    ) {
        val doc = Jsoup.parseBodyFragment(html)

        NovelImageSources.promoteLazySources(doc.body())

        doc.selectFirst("img, source")!!.attr(attribute) shouldBe expected
    }

    companion object {
        @JvmStatic
        fun lazyPictures() = listOf(
            Arguments.of("no src", """<img data-src="a.jpg">""", "src", "a.jpg"),
            Arguments.of(
                "placeholder src",
                """<img src="data:image/gif;base64,R0lG" data-src="a.jpg">""",
                "src",
                "a.jpg",
            ),
            Arguments.of("spinner src", """<img src="/spinner.gif" data-src="a.jpg">""", "src", "a.jpg"),
            Arguments.of("lazy-src", """<img data-lazy-src="a.jpg">""", "src", "a.jpg"),
            Arguments.of("original", """<img data-original="a.jpg">""", "src", "a.jpg"),
            Arguments.of(
                "srcset",
                """<img src="p.gif" data-srcset="a.jpg 1x, b.jpg 2x">""",
                "srcset",
                "a.jpg 1x, b.jpg 2x",
            ),
            Arguments.of(
                "picture source",
                """<picture><source data-srcset="a.webp"><img src="p.gif"></picture>""",
                "srcset",
                "a.webp",
            ),
            Arguments.of(
                "data: lazy address",
                """<img src="a.jpg" data-src="data:image/gif;base64,R0lG">""",
                "src",
                "a.jpg",
            ),
            Arguments.of("blank lazy address", """<img src="a.jpg" data-src=" ">""", "src", "a.jpg"),
            Arguments.of("not lazy", """<img src="a.jpg">""", "src", "a.jpg"),
        )
    }
}
