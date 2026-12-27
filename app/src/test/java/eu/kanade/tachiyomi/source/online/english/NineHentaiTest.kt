package eu.kanade.tachiyomi.source.online.english

import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.online.HttpSource
import eu.kanade.tachiyomi.source.online.MetadataSource
import exh.metadata.metadata.NineHentaiSearchMetadata
import exh.metadata.metadata.base.RaisedTag
import exh.util.linkUri
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.jsoup.Jsoup
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource

/** A NineHentai gallery link imports as its gallery, and its page parses into namespaced metadata. */
class NineHentaiTest {

    private val source = NineHentai(
        mockk<HttpSource>(relaxed = true) { every { baseUrl } returns "https://9hentai.so" },
        mockk(relaxed = true),
    )

    private suspend fun parsed(book: NineHentai.Book? = null) = NineHentaiSearchMetadata().also {
        source.parseIntoMetadata(
            it,
            NineHentai.GalleryInput(Jsoup.parse(GALLERY, "https://9hentai.so/g/$ID/"), book),
        )
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("links")
    fun `a link maps to its gallery`(url: String, expected: String?) = runTest {
        source.mapUrlToMangaUrl(linkUri(url)) shouldBe expected
    }

    @Test
    fun `the gallery id comes from the page address`() = runTest {
        parsed().nhId shouldBe ID
    }

    @Test
    fun `the cover comes from the site's own image host`() = runTest {
        parsed().thumbnailUrl shouldBe "https://i.9hentai.so/images/$ID/cover.jpg"
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("imageServers")
    fun `the cover and cached previews use the gallery image directory`(
        server: String?,
        cover: String,
        preview: String,
    ) = runTest {
        val json = Json { ignoreUnknownKeys = true }
        val response = """{"id":$ID,"image_server":${json.encodeToString(server)}}"""
        val book = json.decodeFromString<NineHentai.Book>(response)
        val metadata = parsed(book).apply { mangaId = 1L }
        metadata.thumbnailUrl shouldBe cover

        val flat = metadata.flatten()
        val cached = spyk(source) {
            every { getMangaId } returns mockk<MetadataSource.GetMangaId> {
                coEvery { awaitId(any(), any()) } returns 1L
            }
            every { getFlatMetadataById } returns mockk<MetadataSource.GetFlatMetadataById> {
                coEvery { await(1L) } returns flat
            }
        }
        val manga = SManga.create().apply { url = "/g/$ID/" }
        cached.getPagePreviewList(manga, emptyList(), 1).pagePreviews.last().imageUrl shouldBe preview
    }

    @Test
    fun `the page count reads from the pages line`() = runTest {
        parsed().pageCount shouldBe 24
    }

    @Test
    fun `the site's Tag label is stored under the shared tags namespace`() = runTest {
        parsed().tags shouldContain RaisedTag("tags", "big breasts", 0)
    }

    @Test
    fun `another label is stored as its own namespace`() = runTest {
        parsed().tags shouldContain RaisedTag("artist", "someone", 0)
    }

    @Test
    fun `the counts come from the api`() = runTest {
        parsed(NineHentai.Book(id = ID, totalFavorite = 7)).favorites shouldBe 7
    }

    companion object {
        private const val ID = 456

        private val GALLERY = """
            <html><body>
            <div id="info">
              <h1>Gallery Title</h1>
              <h2>Alt Title</h2>
              <div>24 pages</div>
              <div>Uploaded <time>3 days ago</time></div>
              <section id="tags">
                <div class="tag-container field-name">Tag: <span class="tags"><a class="tag">big breasts</a></span></div>
                <div class="tag-container field-name">Artist: <span class="tags"><a class="tag">someone</a></span></div>
              </section>
            </div>
            </body></html>
        """.trimIndent()

        @JvmStatic
        fun imageServers() = listOf(
            Arguments.of(
                "https://cdn.example/path/abc/",
                "https://cdn.example/path/abc/1.jpg",
                "https://cdn.example/path/abc/preview/24t.jpg",
            ),
            Arguments.of(
                null,
                "https://i.9hentai.so/images/$ID/cover.jpg",
                "https://i.9hentai.so/images/$ID/preview/24t.jpg",
            ),
            Arguments.of(
                "invalid",
                "https://i.9hentai.so/images/$ID/cover.jpg",
                "https://i.9hentai.so/images/$ID/preview/24t.jpg",
            ),
        )

        @JvmStatic
        fun links() = listOf(
            Arguments.of("https://9hentai.so/g/$ID/", "/g/$ID"),
            Arguments.of("https://www.9hentai.so/g/$ID", "/g/$ID"),
            Arguments.of("https://9hentai.so/t/$ID/", null),
            Arguments.of("https://9hentai.so/g/", null),
        )
    }
}
