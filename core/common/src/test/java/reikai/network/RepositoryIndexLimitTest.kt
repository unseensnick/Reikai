package reikai.network

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeSameInstanceAs
import io.mockk.every
import io.mockk.mockk
import okhttp3.Interceptor
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.Source
import okio.Timeout
import okio.blackholeSink
import okio.buffer
import org.junit.jupiter.api.Test

class RepositoryIndexLimitTest {

    @Test
    fun `an index of exactly the cap is read whole`() {
        zeros(MAX_REPOSITORY_INDEX_BYTES).capRepositoryIndex().readAll(blackholeSink()) shouldBe
            MAX_REPOSITORY_INDEX_BYTES
    }

    @Test
    fun `an index past the cap fails the read`() {
        shouldThrow<RepositoryIndexTooLargeException> {
            zeros(MAX_REPOSITORY_INDEX_BYTES + 1).capRepositoryIndex().readAll(blackholeSink())
        }
    }

    @Test
    fun `a repository index past the cap on the wire fails the read, whatever it unzips to`() {
        val response = RepositoryIndexWireCap.intercept(
            chain(repositoryIndexRequest(URL), zeros(MAX_REPOSITORY_INDEX_BYTES + 1)),
        )

        shouldThrow<RepositoryIndexTooLargeException> { response.body.source().readAll(blackholeSink()) }
    }

    @Test
    fun `a repository index declaring more than the cap fails before its body is read`() {
        val body = zeros(MAX_REPOSITORY_INDEX_BYTES + 1)

        shouldThrow<RepositoryIndexTooLargeException> {
            RepositoryIndexWireCap.intercept(chain(repositoryIndexRequest(URL), body, MAX_REPOSITORY_INDEX_BYTES + 1))
        }
    }

    @Test
    fun `other downloads pass the wire cap untouched`() {
        val chain = chain(Request.Builder().url(URL).build(), zeros(MAX_REPOSITORY_INDEX_BYTES + 1))

        RepositoryIndexWireCap.intercept(chain) shouldBeSameInstanceAs chain.proceed(chain.request())
    }

    private fun chain(request: Request, body: BufferedSource, contentLength: Long = -1): Interceptor.Chain {
        val response = Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .body(body.asResponseBody(contentLength = contentLength))
            .build()
        return mockk {
            every { request() } returns request
            every { proceed(any()) } returns response
        }
    }

    /** Generated as it is read, so the test never holds the index in memory. */
    private fun zeros(size: Long) = object : Source {
        private var left = size

        override fun read(sink: Buffer, byteCount: Long): Long {
            if (left == 0L) return -1
            val n = minOf(byteCount, left, CHUNK.size.toLong())
            sink.write(CHUNK, 0, n.toInt())
            left -= n
            return n
        }

        override fun timeout() = Timeout.NONE

        override fun close() = Unit
    }.buffer()

    private companion object {
        val CHUNK = ByteArray(8192)
        const val URL = "https://repo.example/index.min.json"
    }
}
