package reikai.translate.page.model

import com.sun.net.httpserver.HttpServer
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import okhttp3.Cache
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okio.Buffer
import okio.ForwardingSource
import okio.buffer
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class ModelDownloaderTest {

    @TempDir
    lateinit var dir: File

    private val content = "a model's bytes".toByteArray()
    private val model = Model(content.size.toLong(), sha256(content))
    private var served = content
    private var requests = 0

    // The bytes the server handed over, and what it does as it reports its end
    private var consumed = 0L
    private var atEnd: () -> Unit = {}

    /** How a server fails [model], when it does: another file's bytes, an error page, or a connection lost part way. */
    enum class Failure(val code: Int, val atEnd: () -> Unit = {}, val bytes: (ByteArray) -> ByteArray) {
        OTHER_BYTES(200, bytes = { it.reversedArray() }),
        NOT_FOUND(404, bytes = { it }),
        CONNECTION_LOST(200, atEnd = { throw IOException("connection reset") }, bytes = { it.copyOf(it.size / 2) }),
    }

    private var failure: Failure? = null

    private val client = OkHttpClient.Builder().addInterceptor { chain ->
        requests++
        val failing = failure.takeIf { chain.request().url.toString() == model.url }
        val body = object : ForwardingSource(Buffer().write(failing?.bytes?.invoke(served) ?: served)) {
            override fun read(sink: Buffer, byteCount: Long): Long = super.read(sink, byteCount).also {
                if (it < 0) (failing?.atEnd ?: atEnd)() else consumed += it
            }
        }
        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(failing?.code ?: 200).message("")
            .body(body.buffer().asResponseBody("application/octet-stream".toMediaType(), served.size.toLong()))
            .build()
    }.build()

    @Test
    fun `a file whose hash matches is kept under its name`() = runTest {
        val downloader = ModelDownloader({ client }, dir, StandardTestDispatcher(testScheduler))

        val fetched = downloader.fetch(listOf(model))

        fetched shouldBe true
        downloader.fileOf(model).readBytes().contentEquals(content) shouldBe true
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Failure::class)
    fun `a file that cannot be fetched whole is dropped, part file and all, and the next one still lands`(
        failure: Failure,
    ) = runTest {
        this@ModelDownloaderTest.failure = failure
        val next = model.copy(fileName = "next.onnx")
        val downloader = ModelDownloader({ client }, dir, StandardTestDispatcher(testScheduler))

        val fetched = downloader.fetch(listOf(model, next))

        fetched shouldBe false
        dir.list().orEmpty().toList() shouldBe listOf("next.onnx")
    }

    // The shared client's cache holds 5 MiB, so one model written to it drops every other answer kept there
    @Test
    fun `a model is not also written to the client's HTTP cache`() = runTest {
        val cache = Cache(File(dir, "http"), 1L shl 20)
        val cached = OkHttpClient.Builder().cache(cache).callTimeout(10.seconds).build()

        val fetched = Server(stall = Duration.ZERO).use {
            ModelDownloader({ cached }, File(dir, "models")).fetch(listOf(it.model))
        }

        (fetched to cache.writeSuccessCount()) shouldBe (true to 0)
        cache.close()
    }

    // The shared client ends a whole call at two minutes, which a 208 MB model on slow Wi-Fi outlasts
    @Test
    fun `a model that arrives slowly is not cut off by the client's limit on a whole call`() = runTest {
        val limited = OkHttpClient.Builder().callTimeout(500.milliseconds).readTimeout(10.seconds).build()

        val fetched = Server(stall = 1.5.seconds).use { ModelDownloader({ limited }, dir).fetch(listOf(it.model)) }

        fetched shouldBe true
    }

    @Test
    fun `a connection gone quiet still ends at the client's read timeout`() = runTest {
        val impatient = OkHttpClient.Builder().readTimeout(300.milliseconds).build()

        val fetched = Server(stall = 5.seconds).use { ModelDownloader({ impatient }, dir).fetch(listOf(it.model)) }

        (fetched to dir.list().orEmpty().toList()) shouldBe (false to emptyList())
    }

    // Delete waits for the download to end, so one waiting out a quiet connection would hold it up
    @Test
    fun `a download cancelled while its connection is quiet ends at once`() = runTest {
        val patient = OkHttpClient.Builder().readTimeout(30.seconds).build()
        Server(stall = 5.seconds).use { server ->
            val halfRead = CountDownLatch(1)
            val fetch = launch(Dispatchers.IO) {
                val _ = ModelDownloader({ patient }, dir).fetch(listOf(server.model)) { _, _ -> halfRead.countDown() }
            }
            val reached = withContext(Dispatchers.IO) {
                // Then long enough to be waiting in the next read, which alone does not see the cancellation
                halfRead.await(20, TimeUnit.SECONDS).also { delay(500.milliseconds) }
            }

            fetch.cancelAndJoin()

            (reached to server.resumed) shouldBe (true to false)
        }
        dir.list().orEmpty().toList() shouldBe emptyList()
    }

    @Test
    fun `a file already on the device is not fetched again`() = runTest {
        val downloader = ModelDownloader({ client }, dir, StandardTestDispatcher(testScheduler))
        val _ = downloader.fetch(listOf(model))

        val _ = downloader.fetch(listOf(model))

        requests shouldBe 1
    }

    @Test
    fun `deleting the models frees their bytes and leaves them to fetch again`() = runTest {
        val downloader = ModelDownloader({ client }, dir, StandardTestDispatcher(testScheduler))
        val _ = downloader.fetch(listOf(model))
        val held = downloader.listing().bytes

        val deleted = downloader.deleteAll()

        held shouldBe model.bytes
        deleted shouldBe true
        downloader.listing().bytes shouldBe 0L
        downloader.missingBytes(listOf(model)) shouldBe model.bytes
    }

    @Test
    fun `a download cancelled as it reaches the end keeps nothing`() = runTest {
        val downloader = ModelDownloader({ client }, dir, StandardTestDispatcher(testScheduler))
        val fetch = launch { val _ = downloader.fetch(listOf(model)) }
        atEnd = { fetch.cancel() }

        fetch.join()

        dir.listFiles().orEmpty().map { it.name } shouldBe emptyList()
    }

    @Test
    fun `Delete while a download is finishing waits for it, then leaves the folder empty`() = runTest {
        val downloader = ModelDownloader({ client }, dir, StandardTestDispatcher(testScheduler))
        var ending = false
        var deleted: Boolean? = null
        var deletedMidDownload: Boolean? = null
        // WorkManager reports a cancelled download finished before its worker stops, so Delete can meet it here
        atEnd = {
            ending = true
            launch(start = CoroutineStart.UNDISPATCHED) {
                deleted = downloader.deleteAll()
                deletedMidDownload = ending
            }
            ending = false
        }

        val _ = downloader.fetch(listOf(model))
        advanceUntilIdle()

        deletedMidDownload shouldBe false
        deleted shouldBe true
        dir.listFiles().orEmpty().map { it.name } shouldBe emptyList()
    }

    @Test
    fun `a server sending more than the model's size is cut off at it`() = runTest {
        served = content + ByteArray(1 shl 20)
        val downloader = ModelDownloader({ client }, dir, StandardTestDispatcher(testScheduler))

        val fetched = downloader.fetch(listOf(model))

        fetched shouldBe false
        (consumed < served.size) shouldBe true
    }

    @Test
    fun `a model a later release dropped is deleted, and a listed one and its part stay`() = runTest {
        listOf("model.onnx", "model.onnx.part", "sam.onnx", "sam.onnx_data.part").forEach {
            File(dir, it).writeText("x")
        }

        ModelDownloader({ client }, dir, StandardTestDispatcher(testScheduler)).dropUnlisted(listOf(model))

        dir.list().orEmpty().sorted() shouldBe listOf("model.onnx", "model.onnx.part")
    }

    /** A real server sending half of [content], nothing for [stall], then the rest. */
    private inner class Server(stall: Duration) : AutoCloseable {
        @Volatile var resumed = false
        private val closing = CountDownLatch(1)
        private val threads = Executors.newCachedThreadPool()
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            executor = threads
            createContext("/") { exchange ->
                exchange.sendResponseHeaders(200, content.size.toLong())
                val half = content.size / 2
                exchange.responseBody.write(content, 0, half)
                exchange.responseBody.flush()
                resumed = !closing.await(stall.inWholeMilliseconds, TimeUnit.MILLISECONDS)
                exchange.responseBody.use { it.write(content, half, content.size - half) }
            }
            start()
        }
        val model = this@ModelDownloaderTest.model.copy(host = "http://127.0.0.1:${server.address.port}")

        override fun close() {
            closing.countDown()
            server.stop(0)
            threads.shutdownNow()
        }
    }

    private data class Model(
        override val bytes: Long,
        override val sha256: String,
        override val fileName: String = "model.onnx",
        val host: String = "https://example.invalid",
    ) : ModelFile {
        override val url get() = "$host/$fileName"
    }

    private fun sha256(bytes: ByteArray) =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
