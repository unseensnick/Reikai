package reikai.novel.download

import android.util.Base64
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.mockk.every
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import okhttp3.Headers.Companion.headersOf
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import reikai.novel.content.NovelHtmlUtils
import reikai.novel.content.RenderTarget
import reikai.novel.network.NovelImageClient
import java.util.concurrent.atomic.AtomicReference

/** A downloaded chapter's copy must not send either reader back to the network for an image. */
class NovelChapterImageInlinerTest {

    /** The image host, answering every address with a few bytes of image. */
    private val fetched = mutableListOf<String>()
    private val referers = mutableListOf<String?>()
    private val noStore = mutableListOf<Boolean>()
    private val client = OkHttpClient.Builder()
        .addInterceptor { chain ->
            fetched += chain.request().url.toString()
            referers += chain.request().header("Referer")
            noStore += chain.request().cacheControl.noStore
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .header("Content-Type", "image/png")
                .body(byteArrayOf(1, 2, 3).toResponseBody())
                .build()
        }
        .build()

    @BeforeEach
    fun setUp() {
        mockkStatic(Base64::class)
        every { Base64.encodeToString(any(), any()) } returns "AQID"
    }

    @AfterEach
    fun tearDown() = unmockkStatic(Base64::class)

    private suspend fun inlined(html: String) =
        Jsoup.parse(inlineChapterImages(html, "https://site.example/chapter/1", images)).selectFirst("img")!!

    private val images get() = NovelImageClient(client, headersOf("Referer", "https://site.example/"))

    @Test
    fun `a picture on another site is fetched without the source's headers`() = runTest {
        // The token each picture reached the plain client with; a picture that skips it records nothing.
        val tokensSentElsewhere = mutableListOf<String?>()
        val plain = OkHttpClient.Builder().addInterceptor { chain ->
            tokensSentElsewhere += chain.request().header("X-Token")
            chain.proceed(chain.request())
        }.build()
        val guarded = NovelImageClient(
            client,
            headersOf("X-Token", "secret"),
            site = "https://site.example/",
            elsewhere = NovelImageClient(
                plain.newBuilder().addInterceptor(client.interceptors.single()).build(),
                headersOf(),
            ),
        )

        val _ =
            inlineChapterImages(
                """<img src="https://attacker.example/p.png">""",
                "https://site.example/chapter/1",
                guarded,
            )

        tokensSentElsewhere shouldBe listOf(null)
    }

    @Test
    fun `an image with a srcset is stored with no remote candidate left`() = runTest {
        val img = inlined("""<p><img src="/a.jpg" srcset="/a-800.jpg 800w, /a-1600.jpg 1600w"></p>""")

        (img.attr("src").startsWith("data:") to img.hasAttr("srcset")) shouldBe (true to false)
    }

    @Test
    fun `an image with only a srcset is stored from its widest candidate`() = runTest {
        val _ = inlined("""<p><img srcset="/a-800.jpg 800w, /a-1600.jpg 1600w"></p>""")

        fetched shouldBe listOf("https://site.example/a-1600.jpg")
    }

    /** Every address the host was asked for; [oversized] answers past the 5 MB cap, [gone] with a 404. */
    private val asked = mutableListOf<String>()

    private suspend fun storedWith(html: String, oversized: String = "", gone: String = ""): Element {
        val host = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val path = chain.request().url.encodedPath
                asked += path
                val answer = Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                when (path) {
                    oversized -> answer.code(200).message("OK").body(ByteArray(5 * 1024 * 1024 + 1).toResponseBody())
                        .build()
                    gone -> answer.code(404).message("Gone").body(ByteArray(0).toResponseBody()).build()
                    else -> chain.proceed(chain.request())
                }
            }
            .addInterceptor(client.interceptors.single())
            .build()
        val stored = inlineChapterImages(html, "https://site.example/chapter/1", NovelImageClient(host, headersOf()))
        return Jsoup.parse(stored).selectFirst("img")!!
    }

    @Test
    fun `an image whose widest candidate is over the cap is stored from the next one`() = runTest {
        val img = storedWith("""<img srcset="/a-800.jpg 800w, /a-1600.jpg 1600w">""", oversized = "/a-1600.jpg")

        (asked to img.attr("src").startsWith("data:")) shouldBe (listOf("/a-1600.jpg", "/a-800.jpg") to true)
    }

    /** A loader that fills only src leaves its placeholder in the srcset, which is no picture to prefer. */
    @Test
    fun `a srcset of placeholders beside a real src is stored from src`() = runTest {
        val img = storedWith("""<img data-src="/real.jpg" srcset="data:image/gif;base64,R0lGOD">""")

        (asked to img.attr("src").startsWith("data:image/png")) shouldBe (listOf("/real.jpg") to true)
    }

    /** A loader that fills only the srcset leaves a spinner in src, which must never replace the picture. */
    @Test
    fun `an image none of whose candidates store keeps its srcset and is never stored from src`() = runTest {
        val img = storedWith("""<img src="/spinner.gif" srcset="/a-800.jpg 800w">""", gone = "/a-800.jpg")

        (asked to img.attributes().associate { it.key to it.value }) shouldBe
            (listOf("/a-800.jpg") to mapOf("src" to "/spinner.gif", "srcset" to "/a-800.jpg 800w"))
    }

    /** Both readers show a srcset over src, and a lazy loader leaves its placeholder in src. */
    @ParameterizedTest
    @ValueSource(
        strings = [
            """<img src="data:image/gif;base64,R0lGOD" srcset="/ill-800.jpg 800w">""",
            """<img src="/spinner.gif" data-srcset="/ill-800.jpg 800w">""",
        ],
    )
    fun `a lazy-load placeholder in src is stored as the picture its srcset names`(html: String) = runTest {
        val _ = inlined(html)

        fetched shouldBe listOf("https://site.example/ill-800.jpg")
    }

    @Test
    fun `a lazy-loaded picture is stored as its real address`() = runTest {
        val _ = inlined("""<img src="/spinner.gif" data-src="/ill.jpg">""")

        fetched shouldBe listOf("https://site.example/ill.jpg")
    }

    /** The readers' prune runs the same lazy-picture step over the stored copy, which must not undo the inlining. */
    @Test
    fun `a stored lazy-loaded picture reaches the readers inline`() = runTest {
        val stored = inlineChapterImages(
            """<img src="/spinner.gif" data-src="/ill.jpg" data-srcset="/ill-800.jpg 800w">""",
            "https://site.example/chapter/1",
            images,
        )
        val read = NovelHtmlUtils.sanitizeForRender(
            stored,
            RenderTarget.TEXT_VIEW,
            keepEmbeddedCss = true,
            keepEmbeddedJs = false,
            blockMedia = false,
        )

        Jsoup.parse(read).selectFirst("img")!!.attributes().associate { it.key to it.value } shouldBe
            mapOf("src" to "data:image/png;base64,AQID")
    }

    @Test
    fun `a protocol-relative picture from a source with no site is stored as both readers show it`() = runTest {
        val _ = inlineChapterImages("""<img src="//cdn.example/a.jpg">""", "", images)

        fetched shouldBe listOf("https://cdn.example/a.jpg")
    }

    @Test
    fun `a backslash in a picture's address is stored as both readers show it`() = runTest {
        val _ = inlined("""<img src="\a.jpg">""")

        fetched shouldBe listOf("https://site.example/a.jpg")
    }

    @Test
    fun `a relative picture from a source with no web site is left as it came`() = runTest {
        val _ = inlineChapterImages("""<img src="/a.jpg">""", "file:///sdcard/", images)

        fetched shouldBe emptyList()
    }

    @Test
    fun `an image already stored inline is left as it is`() = runTest {
        val _ = inlined("""<img src="data:image/png;base64,AQID">""")

        fetched shouldBe emptyList()
    }

    @Test
    fun `a stored image is fetched with its source's image headers`() = runTest {
        val _ = inlined("""<img src="/a.jpg">""")

        referers shouldBe listOf("https://site.example/")
    }

    /** OkHttp's own cache would keep a failed answer, which downloading the chapter again then reads back. */
    @Test
    fun `a stored image is fetched past the network cache`() = runTest {
        val _ = inlined("""<img src="/a.jpg">""")

        noStore shouldBe listOf(true)
    }

    @Test
    fun `a picture is stored as one self-contained image`() = runTest {
        val img = inlined("""<picture><source srcset="/a-800.jpg 800w"><img alt="a"></picture>""")

        (img.attr("src").startsWith("data:") to img.hasAttr("srcset")) shouldBe (true to false)
    }

    @Test
    fun `an image that cannot be fetched is left as it came`() = runTest {
        val failing = OkHttpClient.Builder()
            .addInterceptor { chain ->
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(404).message("Gone")
                    .body(ByteArray(0).toResponseBody()).build()
            }
            .build()
        val html = """<p><img src="/a.jpg" srcset="/a-800.jpg 800w"></p>"""

        val img = Jsoup.parse(
            inlineChapterImages(html, "https://site.example/chapter/1", NovelImageClient(failing, headersOf())),
        ).selectFirst("img")!!

        (img.attr("src") to img.attr("srcset")) shouldBe ("/a.jpg" to "/a-800.jpg 800w")
    }

    @Test
    fun `a chapter with a picture keeps its leading style block`() = runTest {
        val saved = inlineChapterImages(
            """<style>.x{color:red}</style><p class="x">a</p><img src="/a.png">""",
            "https://site.example/chapter/1",
            images,
        )

        saved shouldContain "<style>.x{color:red}</style>"
    }

    /** A pause cancels the drain mid-chapter, and the pictures left would be fetched for nothing. */
    @Test
    fun `a cancelled save fetches no picture after the one in flight`() = runTest {
        // Read on OkHttp's thread; cancelled once the picture is fetched, so the fetch is recorded first.
        val save = AtomicReference<Job?>()
        val cancelling = OkHttpClient.Builder()
            .addInterceptor { chain -> chain.proceed(chain.request()).also { save.get()?.cancel() } }
            .addInterceptor(client.interceptors.single())
            .build()

        save.set(
            launch {
                val _ = inlineChapterImages(
                    """<img src="/a.png"><img src="/b.png">""",
                    "https://site.example/chapter/1",
                    NovelImageClient(cancelling, headersOf()),
                )
            },
        )
        save.get()!!.join()

        fetched shouldBe listOf("https://site.example/a.png")
    }
}
