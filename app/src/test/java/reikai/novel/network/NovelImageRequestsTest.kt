package reikai.novel.network

import android.content.Context
import eu.kanade.tachiyomi.extension.ExtensionManager
import eu.kanade.tachiyomi.extension.model.Extension
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.online.HttpSource
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.ktor.client.HttpClient
import io.ktor.client.request.HttpRequestBuilder
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import okhttp3.Headers
import okhttp3.Headers.Companion.headersOf
import okhttp3.OkHttpClient
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import reikai.data.coil.NovelImage
import reikai.data.coil.fetchNovelImage
import reikai.domain.novel.LnSourceIdentity
import reikai.domain.novel.NovelPreferences
import reikai.novel.local.LocalNovelPicture
import reikai.novel.local.LocalNovelSource
import reikai.novel.source.NovelSourceManager
import reikai.novel.source.ireader.IReaderSourceHolder
import reikai.novel.source.novelApp
import reikai.util.testAppScope
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.core.common.preference.InMemoryPreferenceStore.InMemoryPreference
import ireader.core.source.HttpSource as IReaderHttpSource

private const val ON_SITE = "https://apk.example/x"

/** Every novel picture is fetched with its own source's client and headers, whatever format it comes in. */
class NovelImageRequestsTest {

    // One client, closed after each test: an unclosed one leaves its engine running on the IO pool.
    private val ktor = HttpClient()

    @AfterEach
    fun closeClient() = ktor.close()

    // A lookalike host that merely ends in the site's name must not get the site's login headers.
    @ParameterizedTest(name = "{0}")
    @CsvSource(
        "https://site.example/a.png, true",
        "https://cdn.site.example/a.png, true",
        "https://evilsite.example/a.png, false",
        "https://site.example.evil/a.png, false",
    )
    fun `a picture is on the site only on its host or a subdomain of it`(url: String, same: Boolean) {
        isSameSite(url, "https://site.example/") shouldBe same
    }

    @Test
    fun `an LNReader source's site is its images' Referer`() {
        lnImageHeaders("UA", "https://site.example/", emptyMap())["Referer"] shouldBe "https://site.example/"
    }

    @Test
    fun `a plugin's own image header wins over the default, whatever its case`() {
        val headers = lnImageHeaders("UA", "https://site.example/", mapOf("referer" to "https://cdn.example/"))

        headers.values("Referer") shouldBe listOf("https://cdn.example/")
    }

    @Test
    fun `a plugin's own user agent wins over the device's`() {
        lnImageHeaders("device", null, mapOf("User-Agent" to "desktop"))["User-Agent"] shouldBe "desktop"
    }

    @Test
    fun `a header no request can carry is dropped and the rest are kept`() {
        val headers = lnImageHeaders("UA", null, mapOf("Bad\nName" to "x", "X-Image" to "1"))

        headers["X-Image"] shouldBe "1"
    }

    @Test
    fun `an LNReader source is answered from the record its last load saved`() = runTest {
        val identity =
            LnSourceIdentity(name = "P", site = "https://site.example/", imageHeaders = mapOf("X-Image" to "1"))

        val headers = requests(seen = mapOf("p" to identity)).forSource("p").headers

        (headers["Referer"] to headers["X-Image"]) shouldBe ("https://site.example/" to "1")
    }

    @Test
    fun `an LNReader source does not wait for the extension scan`() = runTest {
        val identity = LnSourceIdentity(name = "P", site = "https://site.example/")
        val requests = requests(seen = mapOf("p" to identity), scanDone = false)

        requests.forSource("p").headers["Referer"] shouldBe "https://site.example/"
    }

    @Test
    fun `an APK source uses its own headers`() = runTest {
        val headers = requests(loaded = listOf(novelApp(apkSource(headersOf("Referer", "https://apk.example/")))))
            .forSource("tachiyomi:42").headers

        headers["Referer"] shouldBe "https://apk.example/"
    }

    @Test
    fun `a chapter picture on the source's own site gets its headers, a subdomain included`() = runTest {
        requests(loaded = listOf(apkWithToken())).forSource("tachiyomi:42")
            .forUrl("https://cdn.apk.example/p.jpg").headers["X-Token"] shouldBe "secret"
    }

    @Test
    fun `a chapter picture on another site never gets the source's headers`() = runTest {
        requests(loaded = listOf(apkWithToken())).forSource("tachiyomi:42")
            .forUrl("https://attacker.example/p.jpg").headers["X-Token"] shouldBe null
    }

    @Test
    fun `a chapter picture on another site still names the source's site as Referer`() = runTest {
        requests(loaded = listOf(apkWithToken())).forSource("tachiyomi:42")
            .forUrl("https://images.example/p.jpg").headers["Referer"] shouldBe "https://apk.example"
    }

    /** One rule for a picture's plain headers, whichever source kind names the picture. */
    @Test
    fun `a chapter picture on another site gets the plain image headers an LNReader source sends`() = runTest {
        val apk = apkSource(headersOf("User-Agent", "apk-agent", "X-Token", "secret"))

        requests(loaded = listOf(novelApp(apk))).forSource("tachiyomi:42")
            .forUrl("https://images.example/p.jpg").headers shouldBe
            lnImageHeaders("apk-agent", "https://apk.example", emptyMap())
    }

    @Test
    fun `a plugin's own image header stays on its site`() = runTest {
        val identity =
            LnSourceIdentity(name = "P", site = "https://site.example/", imageHeaders = mapOf("X-Image" to "1"))

        requests(seen = mapOf("p" to identity)).forSource("p")
            .forUrl("https://elsewhere.example/p.jpg").headers["X-Image"] shouldBe null
    }

    @Test
    fun `a plugin's own image header reaches a picture on its site`() = runTest {
        val identity =
            LnSourceIdentity(name = "P", site = "https://site.example/", imageHeaders = mapOf("X-Image" to "1"))

        requests(seen = mapOf("p" to identity)).forSource("p")
            .forUrl("https://cdn.site.example/p.jpg").headers["X-Image"] shouldBe "1"
    }

    @Test
    fun `a chapter picture on an IReader source's site gets its cover request headers`() = runTest {
        requests(loaded = listOf(iReaderApp())).forSource("ireader:42")
            .forUrl("https://ir.example/p.jpg").headers["Referer"] shouldBe "https://ir.example/"
    }

    @Test
    fun `an IReader source uses the headers its cover request carries`() = runTest {
        val headers = requests(loaded = listOf(iReaderApp())).forSource("ireader:42").headers

        headers["Referer"] shouldBe "https://ir.example/"
    }

    @Test
    fun `an IReader source is not taken for a tachiyomi one with the same number`() = runTest {
        requests(loaded = listOf(iReaderApp())).forSource("tachiyomi:42").headers["Referer"] shouldBe null
    }

    @Test
    fun `the WebView gets an APK source's own headers`() = runTest {
        requests(loaded = listOf(apkWithToken())).webViewHeaders("tachiyomi:42", ON_SITE) shouldBe
            mapOf("X-Token" to "secret")
    }

    /** A failed page's address is whatever the site named, so a login goes no further than the source's own site. */
    @Test
    fun `a WebView on another host gets no login`() = runTest {
        val apk = novelApp(apkSource(headersOf("Authorization", "secret", "User-Agent", "agent", "Referer", "site")))

        requests(loaded = listOf(apk)).webViewHeaders("tachiyomi:42", "https://elsewhere.example/1.jpg") shouldBe
            mapOf("User-Agent" to "agent", "Referer" to "site")
    }

    /** A WebView whose request names an Origin other than its own kills its renderer, as manga's does. */
    @Test
    fun `the WebView never gets a source's Origin header`() = runTest {
        val apk = novelApp(apkSource(headersOf("Origin", "https://apk.example", "X-Token", "secret")))

        requests(loaded = listOf(apk)).webViewHeaders("tachiyomi:42", ON_SITE) shouldBe mapOf("X-Token" to "secret")
    }

    @Test
    fun `the WebView gets the headers an IReader source's cover request carries`() = runTest {
        requests(loaded = listOf(iReaderApp())).webViewHeaders("ireader:42", "https://ir.example/x") shouldBe
            mapOf("Referer" to "https://ir.example/")
    }

    @Test
    fun `an LNReader source's WebView headers come without waiting for the extension scan`() = runTest {
        (requests(scanDone = false).webViewHeaders("p", ON_SITE).keys - "user-agent") shouldBe emptySet()
    }

    /** A Cloudflare clearance is tied to the agent that earned it, so the WebView must pass as the fetches. */
    @Test
    fun `an LNReader source's WebView sends the user agent its fetches send`() {
        pluginWebViewHeaders("p") { "Device UA" } shouldBe mapOf("user-agent" to "Device UA")
    }

    /** Its fetches send the device agent whatever its pictures ask for, so the WebView must too. */
    @Test
    fun `a plugin's picture user agent does not reach its WebView`() = runTest {
        val identity = LnSourceIdentity(name = "P", site = ON_SITE, imageHeaders = mapOf("User-Agent" to "Picture UA"))

        requests(seen = mapOf("p" to identity)).webViewHeaders("p", ON_SITE)["user-agent"] shouldNotBe "Picture UA"
    }

    @Test
    fun `an app source's WebView takes no plugin user agent`() {
        pluginWebViewHeaders("tachiyomi:42") { "Device UA" } shouldBe emptyMap()
    }

    @Test
    fun `an unknown device user agent sends none rather than an empty one`() {
        pluginWebViewHeaders("p") { "" } shouldBe emptyMap()
    }

    private fun apkWithToken() = novelApp(apkSource(headersOf("X-Token", "secret")))

    private fun apkSource(headers: Headers) = mockk<HttpSource> {
        every { id } returns 42L
        every { name } returns "APK"
        every { lang } returns "en"
        every { supportsLatest } returns false
        every { getFilterList() } returns FilterList()
        every { baseUrl } returns "https://apk.example"
        every { this@mockk.headers } returns headers
        every { client } returns OkHttpClient()
    }

    private fun iReaderApp(): Extension.Loaded {
        val catalogue = mockk<IReaderHttpSource> {
            every { id } returns 42L
            every { name } returns "IReader"
            every { lang } returns "en"
            every { getFilters() } returns emptyList()
            every { getListings() } returns emptyList()
            every { baseUrl } returns "https://ir.example"
            every { getCoverRequest(any()) } answers {
                ktor to HttpRequestBuilder().apply { headers.append("Referer", "https://ir.example/") }
            }
        }
        return novelApp(IReaderSourceHolder(catalogue)).copy(kind = Extension.Kind.IREADER)
    }

    private val plate = byteArrayOf(-119, 80, 78, 71, 1, 2, 3)
    private val plateAddress = LocalNovelSource.pictureAddress("Saga", "Book.epub", "OEBPS/plate.png", 1)
    private val localBooks = mockk<LocalNovelSource> {
        coEvery { picture(plateAddress) } returns LocalNovelPicture(plate, "image/png")
    }

    @Test
    fun `a local chapter's picture is read from its book through the chapter-picture fetch`() = runTest {
        val result = fetchNovelImage(
            NovelImage(plateAddress, LocalNovelSource.ID),
            requests(local = localBooks),
            diskCache = null,
            readCache = true,
            writeCache = true,
        )

        result.source.source().readByteArray().toList() shouldBe plate.toList()
    }

    @Test
    fun `another source's chapter naming a local picture never reads the user's books`() = runTest {
        requests(local = localBooks).localPicture(plateAddress, "lnreader.some-plugin").shouldBeNull()
    }

    private fun requests(
        seen: Map<String, LnSourceIdentity> = emptyMap(),
        loaded: List<Extension.Loaded> = emptyList(),
        scanDone: Boolean = true,
        local: LocalNovelSource? = null,
    ): NovelImageRequests {
        val preferences = NovelPreferences(
            InMemoryPreferenceStore(sequenceOf(InMemoryPreference("ln_seen_novel_sources", seen, emptyMap()))),
        )
        return NovelImageRequests(
            context = mockk<Context>(relaxed = true),
            network = mockk<NetworkHelper> { every { client } returns OkHttpClient() },
            novelPreferences = preferences,
            sourceManager = NovelSourceManager(
                scope = testAppScope(),
                installer = { error("loaded the plugins") },
                extensionManager = mockk<ExtensionManager> {
                    every { loadedNovelExtensionsFlow } returns
                        if (scanDone) flowOf(loaded) else flow { awaitCancellation() }
                },
                prefs = preferences,
            ),
            localNovels = { local ?: error("read a local book") },
        )
    }
}
