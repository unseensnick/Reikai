package reikai.translate.page.model

import android.content.Context
import androidx.work.WorkInfo
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import reikai.domain.translate.TranslationPreferences
import reikai.presentation.recents.EmittingPreferenceStore
import java.io.File
import java.io.RandomAccessFile

/**
 * What a reader needs on the device: manga-ocr only for the phone's own reader, since an engine reads the text, and
 * Check readings' models for no reader, since no page waits on them.
 */
class PageModelsTest {

    @TempDir
    lateinit var dir: File

    @ParameterizedTest(name = "{0} leaves out {1} bytes")
    @CsvSource(
        // The recogniser and its characters (16608794), and manga-ocr's encoder, decoder and vocabulary (116619829)
        "phone, 16608794",
        "same, 133228623",
        "ai, 133228623",
    )
    fun `the bytes to fetch are the models the reader needs`(reader: String, leftOut: Long) {
        PageModel.entries.sumOf { it.bytes } - models().missingBytes(reader) shouldBe leftOut
    }

    @ParameterizedTest(name = "ready {0}, runs [{1}]: {2}")
    @CsvSource(
        "true, FAILED, READY",
        "false, RUNNING, DOWNLOADING",
        "false, FAILED;ENQUEUED, DOWNLOADING",
        "false, FAILED, FAILED",
        "false, CANCELLED, MISSING",
        "false, , MISSING",
    )
    fun `what waits on the models sees a download coming, failed, or none`(
        ready: Boolean,
        runs: String?,
        state: PageModelsState,
    ) {
        val states = runs.orEmpty().split(';').filter { it.isNotEmpty() }.map(WorkInfo.State::valueOf)

        pageModelsState(ready, states) shouldBe state
    }

    @Test
    fun `Check readings needs the recogniser and manga-ocr`() {
        models().checkMissingBytes() shouldBe 133_228_623L
    }

    @Test
    fun `a fetch that leaves every model on the device says they landed, so what waits on them goes on`() = runTest {
        val models = models()
        PageModel.entries.forEach { model ->
            val file = models.fileOf(model).also { it.parentFile?.mkdirs() }
            RandomAccessFile(file, "rw").use { it.setLength(model.bytes) }
        }
        val landed = async(start = CoroutineStart.UNDISPATCHED) { models.landed.first() }

        models.fetch { _, _ -> } shouldBe true
        runCurrent()

        landed.isCompleted shouldBe true
    }

    private fun models(): PageModels {
        val context = mockk<Context> { every { noBackupFilesDir } returns dir }
        return PageModels(context, { mockk() }, TranslationPreferences(EmittingPreferenceStore()))
    }
}
