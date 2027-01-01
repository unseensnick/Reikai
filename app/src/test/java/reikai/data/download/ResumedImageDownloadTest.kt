package reikai.data.download

import com.sun.net.httpserver.HttpServer
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.ProgressListener
import eu.kanade.tachiyomi.network.awaitSuccess
import eu.kanade.tachiyomi.network.newCachelessCallWithProgress
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.test.runTest
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.util.Collections
import kotlin.random.Random

/**
 * A real server behind the app's own resumable call, as a page download meets it. The XOR client is
 * shaped like an extension that decrypts its images in an application interceptor: it never sees the
 * Range the call adds below it, so it decodes a resumed answer from its key's start.
 */
class ResumedImageDownloadTest {

    private val image = Random(7).nextBytes(20_000)
    private val key = "UySkp0BzPhwlvP2V".toByteArray()
    private val ranges: MutableList<String?> = Collections.synchronizedList(mutableListOf())
    private var honoursRange = true
    private var encrypted = true

    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/page.jpg") { exchange ->
            val served = if (encrypted) image.xored() else image
            val range = exchange.requestHeaders.getFirst("Range")
            ranges += range
            val start = range?.takeIf { honoursRange }?.removePrefix("bytes=")?.removeSuffix("-")?.toInt()
            val body = if (start == null) served else served.copyOfRange(start, served.size)
            if (start != null) {
                exchange.responseHeaders.add("Content-Range", "bytes $start-${served.size - 1}/${served.size}")
            }
            exchange.sendResponseHeaders(if (start == null) 200 else 206, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        start()
    }

    private val url = "http://127.0.0.1:${server.address.port}/page.jpg"

    private val decrypting = OkHttpClient.Builder().addInterceptor(Interceptor(::decrypt)).build()

    private fun decrypt(chain: Interceptor.Chain): Response {
        val response = chain.proceed(chain.request())
        val body = response.body
        return response.newBuilder().body(body.bytes().xored().toResponseBody(body.contentType())).build()
    }

    /** A source that serves the image as it is. */
    private val plain = OkHttpClient()

    private val noProgress = object : ProgressListener {
        override fun update(bytesRead: Long, contentLength: Long, done: Boolean) = Unit
    }

    @AfterEach
    fun tearDown() = server.stop(0)

    private fun ByteArray.xored() = ByteArray(size) { (this[it].toInt() xor key[it % key.size].toInt()).toByte() }

    /** Resumes from [cutAt] bytes already on disk, as the downloader does after a dropped connection. */
    private suspend fun resume(client: OkHttpClient, cutAt: Int): ByteArray {
        val disk = ByteArrayOutputStream().apply { write(image, 0, cutAt) }
        ResumedImageDownload.write(
            existingSize = cutAt.toLong(),
            stored = { from -> disk.toByteArray().copyOfRange(from.toInt(), disk.size()) },
            fetch = { from -> client.newCachelessCallWithProgress(GET(url), noProgress, from).awaitSuccess() },
            open = { append -> disk.apply { if (!append) reset() } },
        ).close()
        return disk.toByteArray()
    }

    /** A server can answer a plain request with a part, and need not say how long the whole is. */
    @ParameterizedTest(name = "{0} is refused: {1}")
    @CsvSource(
        "bytes 1000-2999/*, true",
        "bytes 1000-2999/3000, true",
        "bytes 0-1999/3000, true",
        "bytes 0-2999/3000, false",
        "bytes 0-2999/*, false",
    )
    fun `a part of an image asked for whole is refused`(range: String, refused: Boolean) {
        val response = Response.Builder().request(Request.Builder().url(url).build()).protocol(Protocol.HTTP_1_1)
            .code(206).message("").header("Content-Range", range).build()

        val failure = with(ResumedImageDownload) { runCatching { response.requireWholeImage() } }

        failure.isFailure shouldBe refused
    }

    @Test
    fun `an image a source decrypts comes out whole after a resume`() = runTest {
        resume(decrypting, cutAt = 9_999).contentEquals(image) shouldBe true
    }

    @Test
    fun `an image a source decrypts is fetched again whole rather than appended`() = runTest {
        val _ = resume(decrypting, cutAt = 9_999)

        ranges shouldBe listOf("bytes=${9_999 - ResumedImageDownload.OVERLAP}-", null)
    }

    @Test
    fun `a resume whose key happens to line up is appended`() = runTest {
        val _ = resume(decrypting, cutAt = 16 * 600 + ResumedImageDownload.OVERLAP)

        ranges shouldBe listOf("bytes=${16 * 600}-")
    }

    @Test
    fun `a lined-up resume comes out whole`() = runTest {
        resume(decrypting, cutAt = 16 * 600 + ResumedImageDownload.OVERLAP).contentEquals(image) shouldBe true
    }

    @Test
    fun `an image served as it is resumes by appending`() = runTest {
        encrypted = false

        val _ = resume(plain, cutAt = 9_999)

        ranges shouldBe listOf("bytes=${9_999 - ResumedImageDownload.OVERLAP}-")
    }

    @Test
    fun `an image served as it is comes out whole after a resume`() = runTest {
        encrypted = false

        resume(plain, cutAt = 9_999).contentEquals(image) shouldBe true
    }

    @Test
    fun `a little on disk is fetched whole with no range`() = runTest {
        val _ = resume(decrypting, cutAt = 500)

        ranges shouldBe listOf(null)
    }

    @Test
    fun `a server that ignores the range overwrites with the whole image from one fetch`() = runTest {
        honoursRange = false

        resume(decrypting, cutAt = 9_999).contentEquals(image) shouldBe true
        ranges.size shouldBe 1
    }

    /** Answers each fetch in turn with one of [answers], over [onDisk] bytes, and gives what is left on disk. */
    private suspend fun writeOver(onDisk: Int, vararg answers: Response): ByteArray {
        val disk = ByteArrayOutputStream().apply { write(image, 0, onDisk) }
        val left = answers.toMutableList()
        ResumedImageDownload.write(
            existingSize = onDisk.toLong(),
            stored = { from -> disk.toByteArray().copyOfRange(from.toInt(), disk.size()) },
            fetch = { left.removeFirst() },
            open = { append -> disk.apply { if (!append) reset() } },
        ).close()
        return disk.toByteArray()
    }

    private fun answer(
        code: Int,
        from: Int,
        until: Int,
        contentRange: String? = "bytes $from-${until - 1}/${image.size}",
        askedRange: String? = null,
    ): Response = Response.Builder()
        .request(Request.Builder().url(url).apply { askedRange?.let { header("Range", it) } }.build())
        .protocol(Protocol.HTTP_1_1).code(code).message("")
        .apply { if (code == 206 && contentRange != null) header("Content-Range", contentRange) }
        .body(image.copyOfRange(from, until).toResponseBody())
        .build()

    /** 4 KB on disk, and the server sends the next 2 KB of the 20 KB image rather than the rest of it. */
    @Test
    fun `a resume answered with only part of the rest is fetched again whole`() = runTest {
        val saved = writeOver(4096, answer(206, 3072, 5120), answer(200, 0, image.size))

        saved.contentEquals(image) shouldBe true
    }

    @ParameterizedTest
    @ValueSource(strings = ["none", "bytes 3072-19999/*", "bytes 2048-19999/20000"])
    fun `a resume whose range does not say it is the rest is fetched again whole`(range: String) = runTest {
        val resumed = answer(206, 3072, 5120, contentRange = range.takeIf { it != "none" })

        writeOver(4096, resumed, answer(200, 0, image.size)).contentEquals(image) shouldBe true
    }

    @Test
    fun `a whole image answered with only part of it fails rather than being kept`() = runTest {
        val _ = shouldThrow<IOException> { writeOver(0, answer(206, 0, 5120)) }
    }

    /** Some sources pack pages in one file and ask for each page's own bytes. */
    @Test
    fun `a slice the source itself asks for is kept`() = runTest {
        val slice = answer(206, 1000, 3000, askedRange = "bytes=1000-2999")

        writeOver(0, slice).contentEquals(image.copyOfRange(1000, 3000)) shouldBe true
    }

    @Test
    fun `a whole image sent as a 206 that names no range is kept`() = runTest {
        writeOver(0, answer(206, 0, image.size, contentRange = null)).contentEquals(image) shouldBe true
    }

    @Test
    fun `a failure reading the stored overlap closes the resumed answer`() = runTest {
        var closed = false
        val body = object : ResponseBody() {
            override fun contentType() = null
            override fun contentLength() = -1L
            override fun source() = Buffer().write(ByteArray(10))
            override fun close() {
                closed = true
            }
        }
        val partial = Response.Builder().request(Request.Builder().url(url).build()).protocol(Protocol.HTTP_1_1)
            .code(206).message("Partial Content").body(body).build()

        shouldThrow<IOException> {
            ResumedImageDownload.write(
                existingSize = 9_999,
                stored = { throw IOException("unreadable") },
                fetch = { partial },
                open = { ByteArrayOutputStream() },
            )
        }

        closed shouldBe true
    }
}
