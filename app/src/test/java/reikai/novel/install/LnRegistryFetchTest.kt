package reikai.novel.install

import com.sun.net.httpserver.HttpServer
import eu.kanade.tachiyomi.network.HttpException
import eu.kanade.tachiyomi.network.NetworkHelper
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.GzipSink
import okio.buffer
import org.junit.jupiter.api.Test
import reikai.network.MAX_REPOSITORY_INDEX_BYTES
import reikai.network.RepositoryIndexTooLargeException
import reikai.novel.registry.LnRepoInfo
import java.net.InetSocketAddress
import java.util.concurrent.TimeUnit

/** A repo index is fetched the way Mihon fetches an extension store index (ExtensionStoreService.fetch). */
class LnRegistryFetchTest {

    private val repo = "https://repo.test/plugins.min.json"
    private val sent = mutableListOf<Request>()
    private val callTimeouts = mutableListOf<Long>()

    private fun installerAnswering(code: Int, body: String = "[]"): LnPluginInstaller {
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                sent += chain.request()
                callTimeouts += TimeUnit.NANOSECONDS.toSeconds(chain.call().timeout().timeoutNanos())
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(code)
                    .message("")
                    .body(body.toResponseBody())
                    .build()
            }
            .build()
        return installer(client)
    }

    private fun installer(client: OkHttpClient): LnPluginInstaller {
        val network = mockk<NetworkHelper> { every { this@mockk.client } returns client }
        return LnPluginInstaller(network, mockk(), mockk(), mockk(), mockk(relaxed = true))
    }

    @Test
    fun `a gzip encoded plugin registry is bounded after decompression`() = runTest {
        val compressed = Buffer()
        val spaces = ByteArray(8192) { ' '.code.toByte() }
        GzipSink(compressed).buffer().use { gzip ->
            gzip.writeUtf8("[]")
            repeat((MAX_REPOSITORY_INDEX_BYTES / spaces.size).toInt()) { gzip.write(spaces) }
        }
        val bytes = compressed.readByteArray()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/plugins.min.json") { exchange ->
                exchange.responseHeaders.set("Content-Encoding", "gzip")
                exchange.sendResponseHeaders(200, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
            start()
        }
        try {
            shouldThrow<RepositoryIndexTooLargeException> {
                installer(OkHttpClient()).fetchRepo("http://127.0.0.1:${server.address.port}/plugins.min.json")
            }
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `a repo the server refuses fails with the server's status code`() = runTest {
        val installer = installerAnswering(code = 404)

        shouldThrow<HttpException> { installer.fetchRepo(repo) }.code shouldBe 404
    }

    @Test
    fun `a repo index may be answered from the cache for ten minutes`() = runTest {
        val _ = installerAnswering(code = 200).fetchRepo(repo)

        sent.single().cacheControl.maxAgeSeconds shouldBe 600
    }

    @Test
    fun `a repo's own details are read from beside its plugin list`() = runTest {
        val _ = installerAnswering(code = 200, body = """{"name":"My plugins"}""")
            .fetchInfo("https://repo.test/owner/raw/.dist/plugins.min.json")

        sent.single().url.toString() shouldBe "https://repo.test/owner/raw/.dist/repo.json"
    }

    @Test
    fun `a repo's own details may not hold its plugin list back for long`() = runTest {
        val _ = installerAnswering(code = 200, body = """{"name":"My plugins"}""").fetchInfo(repo)

        callTimeouts shouldBe listOf(5L)
    }

    @Test
    fun `a link in a repo's details that is not a web address is dropped`() = runTest {
        val body = """{"name":"My plugins","website":"intent://x","iconUrl":"file:///x.png"}"""

        installerAnswering(code = 200, body = body).fetchInfo(repo) shouldBe LnRepoInfo("My plugins")
    }

    @Test
    fun `details with a blank name are ignored`() = runTest {
        installerAnswering(code = 200, body = """{"name":" "}""").fetchInfo(repo) shouldBe null
    }
}
