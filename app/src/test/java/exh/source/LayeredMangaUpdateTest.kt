package exh.source

import android.net.Uri
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.HttpException
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.model.SMangaUpdate
import eu.kanade.tachiyomi.source.model.UpdateStrategy
import eu.kanade.tachiyomi.source.online.HttpSource
import eu.kanade.tachiyomi.source.online.MetadataSource
import eu.kanade.tachiyomi.source.online.all.AsmHentai
import eu.kanade.tachiyomi.source.online.all.HentaiFox
import eu.kanade.tachiyomi.source.online.all.Hitomi
import eu.kanade.tachiyomi.source.online.all.Koharu
import eu.kanade.tachiyomi.source.online.all.Lanraragi
import eu.kanade.tachiyomi.source.online.all.MangaDex
import eu.kanade.tachiyomi.source.online.all.NHentai
import eu.kanade.tachiyomi.source.online.english.EightMuses
import eu.kanade.tachiyomi.source.online.english.HentaiNexus
import eu.kanade.tachiyomi.source.online.english.NineHentai
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.spyk
import io.mockk.unmockkStatic
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import okhttp3.Headers
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource

/** A gallery wrapper's details refresh keeps what the extension set and the metadata does not carry. */
class LayeredMangaUpdateTest {

    // EightMuses reads the gallery path and Lanraragi builds its metadata url through android.net.Uri.
    @BeforeEach
    fun setUp() {
        mockkStatic(Uri::class)
        every { Uri.parse(any()) } answers {
            val text = firstArg<String>()
            val built = mockk<Uri>(relaxed = true) { every { this@mockk.toString() } returns text }
            mockk<Uri>(relaxed = true) {
                every { pathSegments } returns emptyList()
                every { buildUpon() } returns mockk(relaxed = true) { every { build() } returns built }
            }
        }
    }

    @AfterEach
    fun tearDown() = unmockkStatic(Uri::class)

    @ParameterizedTest(name = "{0}")
    @MethodSource("wrappers")
    fun `a details refresh keeps the extension's fetch-once strategy`(
        name: String,
        wrap: (HttpSource) -> MetadataSource<*, *>,
        body: String,
    ) = runTest {
        val updated = refreshDetails(wrap, body)

        updated.manga().update_strategy shouldBe UpdateStrategy.ONLY_FETCH_ONCE
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("gallerySites")
    fun `a details refresh keeps the extension's author`(
        name: String,
        wrap: (HttpSource) -> MetadataSource<*, *>,
        body: String,
    ) = runTest {
        val updated = refreshDetails(wrap, body) { author = "Circle Name" }

        updated.manga().author shouldBe "Circle Name"
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("untitledGalleries")
    fun `a details refresh keeps the stored title when no one else names it`(
        name: String,
        wrap: (HttpSource) -> MetadataSource<*, *>,
        body: String,
    ) = runTest {
        val updated = refreshDetails(wrap, body)

        updated.manga().title shouldBe "Stored"
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("untitledGalleries")
    fun `a details refresh keeps the title the extension names`(
        name: String,
        wrap: (HttpSource) -> MetadataSource<*, *>,
        body: String,
    ) = runTest {
        val updated = refreshDetails(wrap, body) { title = "From the extension" }

        updated.manga().title shouldBe "From the extension"
    }

    /** An extension may return details and chapters whatever it was asked for; only what was asked is saved. */
    @ParameterizedTest(name = "{0}")
    @MethodSource("wrappers")
    fun `a chapters-only refresh keeps the stored details the extension answers anyway`(
        name: String,
        wrap: (HttpSource) -> MetadataSource<*, *>,
        body: String,
    ) = runTest {
        val updated = refreshDetails(wrap, body, fetchDetails = false, fetchChapters = true) {
            title = "From the extension"
        }

        updated.manga().title shouldBe "Stored"
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("wrappers")
    fun `a details-only refresh keeps the stored chapters the extension answers anyway`(
        name: String,
        wrap: (HttpSource) -> MetadataSource<*, *>,
        body: String,
    ) = runTest {
        val updated = refreshDetails(
            wrap,
            body,
            storedChapters = listOf(SChapter.create().apply { url = "/stored" }),
            extensionChapters = listOf(SChapter.create().apply { url = "/new" }),
        )

        updated.chapters().map { it.url } shouldBe listOf("/stored")
    }

    @Test
    fun `a failed metadata fetch keeps the extension's details and chapters`() = runTest {
        val updated = refreshDetails(
            { HentaiFox(it, mockk(relaxed = true)) },
            "<html></html>",
            code = 503,
            fetchChapters = true,
            extensionChapters = listOf(SChapter.create().apply { url = "/new" }),
        ) { author = "Circle Name" }

        updated.manga().author shouldBe "Circle Name"
        updated.chapters().map { it.url } shouldBe listOf("/new")
    }

    @Test
    fun `a failed metadata fetch keeps the stored tags, which carry their groups`() = runTest {
        val updated = refreshDetails(
            { HentaiFox(it, mockk(relaxed = true)) },
            "<html></html>",
            code = 503,
            storedGenre = "artist: someone",
        ) { genre = "someone" }

        updated.manga().genre shouldBe "artist: someone"
    }

    @Test
    fun `a gallery add still sees a failed metadata fetch, so it can retry`() = runTest {
        val _ = shouldThrow<HttpException> {
            withContext(KeepMetadataErrors) {
                refreshDetails({ HentaiFox(it, mockk(relaxed = true)) }, "<html></html>", code = 503)
            }
        }
    }

    @Test
    fun `Lanraragi reads its metadata from the archive api`() = runTest {
        val requested = mutableListOf<String>()

        val _ = refreshDetails({ Lanraragi(it, mockk(relaxed = true)) }, LANRARAGI_ARCHIVE, requested)

        requested shouldContain "/api/archives/$ARCHIVE_ID/metadata"
    }

    private suspend fun refreshDetails(
        wrap: (HttpSource) -> MetadataSource<*, *>,
        body: String,
        requested: MutableList<String> = mutableListOf(),
        code: Int = 200,
        fetchDetails: Boolean = true,
        fetchChapters: Boolean = false,
        storedChapters: List<SChapter> = emptyList(),
        extensionChapters: List<SChapter> = emptyList(),
        storedGenre: String? = null,
        fromExtension: SManga.() -> Unit = { update_strategy = UpdateStrategy.ONLY_FETCH_ONCE },
    ): SMangaUpdate {
        val delegate = mockk<HttpSource>(relaxed = true) {
            every { versionId } returns 1
            every { lang } returns "en"
            every { baseUrl } returns "https://example.org"
            every { headers } returns Headers.headersOf()
            every { client } returns OkHttpClient.Builder().addInterceptor { chain ->
                requested += chain.request().url.encodedPath
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(code).message("OK")
                    .body(body.toResponseBody("text/html".toMediaType())).build()
            }.build()
            every { mangaDetailsRequest(any()) } returns GET("https://example.org/reader?id=$ARCHIVE_ID")
            // An extension's details parse leaves the url and title unset.
            coEvery { getMangaUpdate(any(), any(), any(), any()) } returns SMangaUpdate(
                SManga.create().apply(fromExtension),
                extensionChapters,
            )
        }
        val source = spyk(wrap(delegate)) {
            every { getMangaId } returns object : MetadataSource.GetMangaId {
                override suspend fun awaitId(url: String, sourceId: Long): Long? = null
            }
        }
        val stored = SManga.create().apply {
            url = "/reader?id=$ARCHIVE_ID"
            title = "Stored"
            genre = storedGenre
        }
        return source.getMangaUpdate(stored, storedChapters, fetchDetails, fetchChapters)
    }

    companion object {
        private const val ARCHIVE_ID = "0123456789abcdef0123456789abcdef01234567"
        private const val LANRARAGI_ARCHIVE = """{"arcid":"$ARCHIVE_ID","isnew":"false","tags":null,""" +
            """"summary":null,"title":"t","pagecount":1,"filename":"f","extension":"zip"}"""

        private const val MANGADEX_TITLE = """{"result":"ok","data":{"id":"uuid","type":"manga",""" +
            """"attributes":{"title":{"en":"t"},"altTitles":[],"description":{},"links":null,""" +
            """"originalLanguage":"ja","lastVolume":null,"lastChapter":null,"contentRating":null,""" +
            """"publicationDemographic":null,"status":null,"year":null,"tags":[]},"relationships":[]}}"""

        // The gallery sites whose metadata names no author, so the extension's stands.
        @JvmStatic
        fun gallerySites() = listOf(
            Arguments.of("HentaiFox", { d: HttpSource -> HentaiFox(d, mockk(relaxed = true)) }, "<html></html>"),
            Arguments.of("AsmHentai", { d: HttpSource -> AsmHentai(d, mockk(relaxed = true)) }, "<html></html>"),
            Arguments.of("Koharu", { d: HttpSource -> Koharu(d, mockk(relaxed = true)) }, "{}"),
            Arguments.of("HentaiNexus", { d: HttpSource -> HentaiNexus(d, mockk(relaxed = true)) }, "<html></html>"),
            Arguments.of("NineHentai", { d: HttpSource -> NineHentai(d, mockk(relaxed = true)) }, "<html></html>"),
            Arguments.of("Hitomi", { d: HttpSource -> Hitomi(d, mockk(relaxed = true)) }, "var galleryinfo = {}"),
        )

        // The wrappers whose metadata names no title from an empty page, so the stored one stands.
        @JvmStatic
        fun untitledGalleries() = gallerySites() + listOf(
            Arguments.of("EightMuses", { d: HttpSource -> EightMuses(d, mockk(relaxed = true)) }, "<html></html>"),
        )

        @JvmStatic
        fun wrappers() = untitledGalleries() + listOf(
            Arguments.of("NHentai", { d: HttpSource -> NHentai(d, mockk(relaxed = true)) }, """{"id":1}"""),
            Arguments.of("Lanraragi", { d: HttpSource -> Lanraragi(d, mockk(relaxed = true)) }, LANRARAGI_ARCHIVE),
            Arguments.of("MangaDex", { d: HttpSource -> MangaDex(d, mockk(relaxed = true)) }, MANGADEX_TITLE),
        )
    }
}
