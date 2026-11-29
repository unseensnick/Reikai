package mihon.data.extension.service

import eu.kanade.tachiyomi.network.NetworkHelper
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.protobuf.ProtoBuf
import mihon.domain.extension.model.ExtensionStore
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.asResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.GzipSink
import okio.Source
import okio.Timeout
import okio.buffer
import org.junit.jupiter.api.Test
import reikai.domain.extension.StoreKeyChangedException
import reikai.network.MAX_REPOSITORY_INDEX_BYTES
import reikai.network.RepositoryIndexTooLargeException

/** The network is the boundary, so the client answers every request with one canned index. */
class ExtensionStoreServiceTest {

    @Test
    fun `an index signed by another key is refused rather than listed under the saved store`() = runTest {
        val result = service(index(signingKey = "other")).getExtensions(store(signingKey = "key"))

        (result.exceptionOrNull() as? StoreKeyChangedException)?.servedName shouldBe "Other"
    }

    @Test
    fun `an index signed by the saved key is listed`() = runTest {
        val result = service(index(signingKey = "key")).getExtensions(store(signingKey = "key"))

        result.isSuccess shouldBe true
    }

    @Test
    fun `an oversized IReader probe retains the failure instead of trying legacy metadata`() = runTest {
        val failure = RepositoryIndexTooLargeException()
        val prefix = Buffer().writeUtf8("[{")
        val body = object : Source {
            override fun read(sink: Buffer, byteCount: Long): Long {
                if (prefix.exhausted()) throw failure
                return prefix.read(sink, byteCount)
            }

            override fun timeout() = Timeout.NONE
            override fun close() = Unit
        }.buffer().asResponseBody()

        val service = service { request ->
            if (request.url.encodedPath == "/index.min.json") body else "No legacy metadata".toResponseBody()
        }

        service.fetch("https://example.org/index.min.json").exceptionOrNull() shouldBe failure
    }

    @Test
    fun `a compressed modern index is bounded after decompression`() = runTest {
        val valid = index(signingKey = "key")
        val short = service { gzipIndex(valid, 0) }
        val long = service { gzipIndex(valid, MAX_REPOSITORY_INDEX_BYTES) }
        val url = "https://example.org/index.json.gz"

        short.fetch(url).getOrThrow().signingKey shouldBe "key"
        (long.fetch(url).exceptionOrNull() is RepositoryIndexTooLargeException) shouldBe true
    }

    @Test
    fun `an oversized response rejected by the HTTP client keeps its repository error`() = runTest {
        val error = RepositoryIndexTooLargeException()
        val service = service { throw error }

        service.fetch("https://example.org/index.json").exceptionOrNull() shouldBe error
    }

    private fun gzipIndex(index: String, paddingBytes: Long): ResponseBody {
        val compressed = Buffer()
        val spaces = ByteArray(8192) { ' '.code.toByte() }
        GzipSink(compressed).buffer().use { gzip ->
            gzip.writeByte('{'.code)
            var remaining = paddingBytes
            while (remaining > 0) {
                val size = minOf(remaining, spaces.size.toLong()).toInt()
                gzip.write(spaces, 0, size)
                remaining -= size
            }
            gzip.writeUtf8(index.drop(1))
        }
        return compressed.asResponseBody("application/gzip".toMediaType())
    }

    private fun service(body: String): ExtensionStoreService =
        service { body.toResponseBody("application/json".toMediaType()) }

    private fun service(bodyFor: (Request) -> ResponseBody): ExtensionStoreService {
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(bodyFor(chain.request()))
                    .build()
            }
            .build()
        val network = mockk<NetworkHelper> { every { this@mockk.client } returns client }
        return ExtensionStoreService(network, Json { ignoreUnknownKeys = true }, ProtoBuf)
    }

    private fun index(signingKey: String) =
        """{"name":"Other","badgeLabel":"Other","signingKey":"$signingKey",""" +
            """"contact":{"website":"https://example.org","discord":null},""" +
            """"extensionList":{"extensions":[]},"extensionListUrl":null}"""

    private fun store(signingKey: String) = ExtensionStore(
        indexUrl = "https://example.org/index.pb",
        name = "Store",
        badgeLabel = "Store",
        signingKey = signingKey,
        contact = ExtensionStore.Contact(website = "https://example.org", discord = null),
        isLegacy = false,
        extensionListUrl = null,
    )
}
