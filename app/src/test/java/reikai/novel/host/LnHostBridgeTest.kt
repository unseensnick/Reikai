package reikai.novel.host

import com.sun.net.httpserver.HttpServer
import eu.kanade.tachiyomi.network.HttpException
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.mockk
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.NullSource
import org.junit.jupiter.params.provider.ValueSource
import reikai.util.messagesLogged
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.Base64
import java.util.concurrent.atomic.AtomicReference

/**
 * Plugins hand the host a JSON `FetchInit`, read field by field so a field with a shape the
 * serializer rejects drops alone rather than aborting the whole fetch; and the fetch itself.
 */
class LnHostBridgeTest {

    private val bridge = LnHostBridge(preferenceStore = mockk(relaxed = true), client = mockk(relaxed = true))

    @Test
    fun `blank options decode to defaults`() {
        bridge.parseFetchOpts("") shouldBe LnHostBridge.FetchOpts()
    }

    @Test
    fun `well-formed options keep their headers`() {
        bridge.parseFetchOpts("""{"method":"GET","headers":{"A":"1"}}""").headers shouldBe mapOf("A" to "1")
    }

    @Test
    fun `a malformed headers shape drops headers but keeps method and body`() {
        // headers is an array, not an object, so strict decode fails and the manual fallback runs:
        // the bad headers become null while method and body survive.
        val opts = bridge.parseFetchOpts("""{"method":"POST","headers":["bad"],"body":"data"}""")

        Triple(opts.method, opts.headers, opts.body) shouldBe Triple("POST", null, "data")
    }

    // A null header failed the strict decode, and the fallback sent the FormData post with no body.
    @Test
    fun `a null header leaves a multipart body in place`() {
        val opts = bridge.parseFetchOpts("""{"method":"POST","headers":{"X-A":null},"multipart":[["k","v"]]}""")

        opts.multipart shouldBe listOf(listOf("k", "v"))
    }

    @Test
    fun `a null header leaves a binary body in place`() {
        val opts = bridge.parseFetchOpts("""{"headers":{"X-A":null},"bodyBase64":"AAE=","binary":true}""")

        (opts.bodyBase64 to opts.binary) shouldBe ("AAE=" to true)
    }

    // A GBK site declares gb2312, which cannot decode the rarer characters its pages carry.
    @Test
    fun `the encoding a plugin names decodes the body over the declared charset`() {
        val gbk = "镕喆".toByteArray(charset("GBK"))
        val bridge = LnHostBridge(
            preferenceStore = mockk(relaxed = true),
            client = OkHttpClient.Builder().addInterceptor { chain ->
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("")
                    .body(gbk.toResponseBody("text/html; charset=gb2312".toMediaType())).build()
            }.build(),
        ) { "agent" }

        val response = bridge.runFetch("https://example.org/c", """{"encoding":"gbk"}""") {}

        LnPluginHost.JSON.parseToJsonElement(response).jsonObject["body"]?.jsonPrimitive?.content shouldBe "镕喆"
    }

    // WuxiaWorld reads its gRPC-web reply through arrayBuffer(), and UTF-8 text cannot carry 0x92.
    // A host that labels nothing may be sending a picture just the same.
    @ParameterizedTest
    @NullSource
    @ValueSource(strings = ["application/grpc-web+proto"])
    fun `a binary response reaches the plugin as its bytes`(contentType: String?) {
        val bytes = byteArrayOf(0, 0, 0, 0, 2, 0x92.toByte(), 0x01)

        val response = answeringWith(bytes, contentType).runFetch("https://example.org/rpc", "{}") {}

        val bodyBase64 = LnPluginHost.JSON.parseToJsonElement(
            response,
        ).jsonObject["bodyBase64"]?.jsonPrimitive?.contentOrNull
        bodyBase64?.let { Base64.getDecoder().decode(it).toList() } shouldBe bytes.toList()
    }

    // The parked worry was a mislabelled GBK page garbled by guessing; a text type keeps its text path.
    @Test
    fun `a text response carries its text and no bytes`() {
        val response = answeringWith("<p>é</p>".toByteArray(), "text/html; charset=utf-8")
            .runFetch("https://example.org/c", "{}") {}

        val body = LnPluginHost.JSON.parseToJsonElement(response).jsonObject
        (body["body"]?.jsonPrimitive?.content to body["bodyBase64"]?.jsonPrimitive?.contentOrNull) shouldBe
            ("<p>é</p>" to null)
    }

    @Test
    fun `a failed fetch records the failure site without the chapter address or exception messages`() {
        val url = "https://example.org/private-chapter?q=private-query#private-fragment"
        val failure = IOException("private-message", IllegalStateException("private-cause"))
        val failing = LnHostBridge(
            preferenceStore = mockk(relaxed = true),
            client = OkHttpClient.Builder().addInterceptor { throw failure }.build(),
        ) { "agent" }
        var reported: Throwable? = null

        val logged = messagesLogged {
            val _ = failing.runFetch(url, "{}") { reported = it }
        }.joinToString()

        reported shouldBe failure
        logged shouldNotContain "private-"
        logged shouldContain "IOException"
        logged shouldContain "IllegalStateException"
        logged shouldContain "LnHostBridgeTest"
    }

    @Test
    fun `a plugin cannot copy a chapter address into the crash log through the console`() {
        val logged = messagesLogged { bridge.log("error", "https://example.org/private-chapter") }

        logged.single() shouldNotContain "private-chapter"
    }

    @Test
    fun `the runtime's own message reaches the log whole`() {
        messagesLogged { bridge.logRuntime("info", "loaded plugin novelbin v1.2.3") } shouldBe
            listOf("loaded plugin novelbin v1.2.3")
    }

    /**
     * Resolving the User-Agent loads the WebView provider, which blocks for seconds on a cold device.
     * The host builds this bridge while holding a Metro singleton lock, so doing it at construction
     * froze every screen waiting on that lock. Reading it per request is what keeps that off the
     * construction path.
     */
    @Test
    fun `constructing the bridge never resolves the user agent`() {
        var resolved = 0

        val _ = LnHostBridge(preferenceStore = mockk(relaxed = true), client = mockk(relaxed = true)) {
            resolved++
            ""
        }

        resolved shouldBe 0
    }

    @Test
    fun `an error status is reported as the failure the plugin's call carries`() {
        var failure: Throwable? = null

        val _ = answering(521).runFetch("https://example.org/browse", "{}") { failure = it }

        failure.shouldBeInstanceOf<HttpException>().code shouldBe 521
    }

    @Test
    fun `an answered request reports no failure`() {
        var failure: Throwable? = null

        val _ = answering(200).runFetch("https://example.org/browse", "{}") { failure = it }

        failure shouldBe null
    }

    // OkHttp replaces a request's Cookie header with the jar's whenever the jar holds any, so a cookie
    // a plugin sets itself (an age gate, a read token) never reached a site that had set one of its own.
    @Test
    fun `a cookie the plugin sets reaches the site beside the ones it stored`() {
        headerSeen("""{"headers":{"Cookie":"fr_read=token"}}""") shouldBe "session=stored; fr_read=token"
    }

    @Test
    fun `a cookie the plugin sets wins over a stored one of the same name`() {
        headerSeen("""{"headers":{"Cookie":"session=mine"}}""") shouldBe "session=mine"
    }

    @Test
    fun `a fetch the plugin sets no User-Agent on goes with the device's`() {
        headerSeen("{}", header = "User-Agent") shouldBe "agent"
    }

    @Test
    fun `a User-Agent the plugin sets wins over the device's, whatever its case`() {
        headerSeen("""{"headers":{"user-agent":"plugin"}}""", header = "User-Agent") shouldBe "plugin"
    }

    // The Rulate plugins send accept-encoding gzip on every call, which turned off OkHttp's own unpacking.
    @Test
    fun `a gzip reply to a plugin that asked for gzip reaches it unpacked`() {
        val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
            createContext("/") { exchange ->
                val packed = java.io.ByteArrayOutputStream().also { out ->
                    java.util.zip.GZIPOutputStream(out).use { it.write("{\"ok\":1}".toByteArray()) }
                }.toByteArray()
                exchange.responseHeaders.add("Content-Encoding", "gzip")
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(200, packed.size.toLong())
                exchange.responseBody.use { it.write(packed) }
            }
            start()
        }
        val response = try {
            LnHostBridge(mockk(relaxed = true), OkHttpClient()) { "agent" }
                .runFetch("http://127.0.0.1:${server.address.port}/api", """{"headers":{"accept-encoding":"gzip"}}""") {
                }
        } finally {
            server.stop(0)
        }

        LnPluginHost.JSON.parseToJsonElement(response).jsonObject["body"]?.jsonPrimitive?.content shouldBe "{\"ok\":1}"
    }

    // Madara-family plugins POST with no body, which OkHttp refuses outright for POST, PUT and PATCH.
    @Test
    fun `a bodyless POST goes out with an empty body`() {
        sent("""{"method":"POST"}""").body?.contentLength() shouldBe 0L
    }

    @Test
    fun `a form post goes out as multipart with each field`() {
        val body = sent("""{"method":"POST","multipart":[["q","dragon"],["page","2"]]}""").body as MultipartBody

        body.parts.map { it.headers?.get("Content-Disposition") } shouldBe
            listOf("form-data; name=\"q\"", "form-data; name=\"page\"")
    }

    // Laravel and Inertia sites refuse a write without the token their cookie carries, echoed as a header.
    @Test
    fun `the site's XSRF cookie is echoed as its header`() {
        sent("{}", jarXsrf = "a%3Db").header("X-XSRF-TOKEN") shouldBe "a=b"
    }

    @Test
    fun `an XSRF header the plugin set is kept`() {
        sent("""{"headers":{"X-XSRF-TOKEN":"mine"}}""", jarXsrf = "a%3Db").header("X-XSRF-TOKEN") shouldBe "mine"
    }

    // The request one fetch sends, with the jar holding [jarXsrf] as the site's XSRF-TOKEN cookie.
    private fun sent(optsJson: String, jarXsrf: String? = null): Request {
        val seen = AtomicReference<Request>()
        val jar = object : CookieJar {
            override fun loadForRequest(url: HttpUrl) =
                listOfNotNull(jarXsrf?.let { Cookie.Builder().name("XSRF-TOKEN").value(it).domain(url.host).build() })

            override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) = Unit
        }
        val client = OkHttpClient.Builder().cookieJar(jar).addInterceptor { chain ->
            seen.set(chain.request())
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("")
                .body("".toResponseBody()).build()
        }.build()
        val _ = LnHostBridge(mockk(relaxed = true), client) { "agent" }.runFetch("https://example.org/api", optsJson) {}
        return seen.get()
    }

    // The [header] a local server receives for one fetch, with the jar holding `session=stored`.
    private fun headerSeen(optsJson: String, header: String = "Cookie"): String? {
        val seen = AtomicReference<String?>()
        val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
            createContext("/") { exchange ->
                seen.set(exchange.requestHeaders.getFirst(header))
                exchange.sendResponseHeaders(200, -1)
                exchange.close()
            }
            start()
        }
        try {
            val stored = object : CookieJar {
                override fun loadForRequest(url: HttpUrl) =
                    listOf(Cookie.Builder().name("session").value("stored").domain(url.host).build())

                override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) = Unit
            }
            val _ = LnHostBridge(mockk(relaxed = true), OkHttpClient.Builder().cookieJar(stored).build()) { "agent" }
                .runFetch("http://127.0.0.1:${server.address.port}/chapter", optsJson) {}
        } finally {
            server.stop(0)
        }
        return seen.get()
    }

    // Answers every request with [bytes] as [contentType], so no request reaches the network.
    private fun answeringWith(bytes: ByteArray, contentType: String?) = LnHostBridge(
        preferenceStore = mockk(relaxed = true),
        client = OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("")
                .body(bytes.toResponseBody(contentType?.toMediaType())).build()
        }.build(),
    ) { "agent" }

    // Answers every request with [code] itself, so no request reaches the network.
    private fun answering(code: Int) = LnHostBridge(
        preferenceStore = mockk(relaxed = true),
        client = OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(code).message("")
                .body("<html></html>".toResponseBody()).build()
        }.build(),
    ) { "agent" }
}
