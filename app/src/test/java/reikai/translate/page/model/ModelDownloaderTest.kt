package reikai.translate.page.model

import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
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
import java.io.File
import java.security.MessageDigest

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

    private val client = OkHttpClient.Builder().addInterceptor { chain ->
        requests++
        val body = object : ForwardingSource(Buffer().write(served)) {
            override fun read(sink: Buffer, byteCount: Long): Long = super.read(sink, byteCount).also {
                if (it < 0) atEnd() else consumed += it
            }
        }
        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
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

    @Test
    fun `a file that does not match its hash is dropped, part file and all`() = runTest {
        served = "something else".toByteArray()
        val downloader = ModelDownloader({ client }, dir, StandardTestDispatcher(testScheduler))

        val fetched = downloader.fetch(listOf(model))

        fetched shouldBe false
        dir.listFiles().orEmpty().map { it.name } shouldBe emptyList<String>()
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

        listOf(held, downloader.listing().bytes, downloader.missingBytes(listOf(model))) shouldBe
            listOf(model.bytes, 0L, model.bytes)
        deleted shouldBe true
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

    private data class Model(override val bytes: Long, override val sha256: String) : ModelFile {
        override val fileName = "model.onnx"
        override val url = "https://example.invalid/model.onnx"
    }

    private fun sha256(bytes: ByteArray) =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
