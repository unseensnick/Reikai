package reikai.translate.page.model

import io.kotest.matchers.shouldBe
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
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

    private val client = OkHttpClient.Builder().addInterceptor { chain ->
        requests++
        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
            .body(served.toResponseBody("application/octet-stream".toMediaType())).build()
    }.build()

    @Test
    fun `a file whose hash matches is kept under its name`() = runTest {
        val downloader = ModelDownloader({ client }, dir, StandardTestDispatcher(testScheduler))

        val fetched = downloader.fetch(listOf(model))

        (fetched to downloader.fileOf(model).readBytes().contentEquals(content)) shouldBe (true to true)
    }

    @Test
    fun `a file that does not match its hash is dropped, part file and all`() = runTest {
        served = "something else".toByteArray()
        val downloader = ModelDownloader({ client }, dir, StandardTestDispatcher(testScheduler))

        val fetched = downloader.fetch(listOf(model))

        (fetched to dir.listFiles().orEmpty().map { it.name }) shouldBe (false to emptyList<String>())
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
        val held = downloader.bytesOnDisk()

        val deleted = downloader.deleteAll()

        listOf(held, downloader.bytesOnDisk(), downloader.missingBytes(listOf(model))) shouldBe
            listOf(model.bytes, 0L, model.bytes)
        deleted shouldBe true
    }

    private data class Model(override val bytes: Long, override val sha256: String) : ModelFile {
        override val fileName = "model.onnx"
        override val url = "https://example.invalid/model.onnx"
    }

    private fun sha256(bytes: ByteArray) =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
