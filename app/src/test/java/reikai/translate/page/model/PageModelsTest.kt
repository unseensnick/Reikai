package reikai.translate.page.model

import android.content.Context
import androidx.work.WorkInfo
import io.kotest.matchers.shouldBe
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import reikai.domain.translate.TranslationPreferences
import reikai.presentation.recents.EmittingPreferenceStore
import reikai.translate.ModelsState
import java.io.File

/**
 * What a reader needs on the device: manga-ocr only for the phone's own reader, since an engine reads the text, and
 * Check readings' models for no reader, since no page waits on them.
 */
class PageModelsTest {

    @TempDir
    lateinit var dir: File

    @ParameterizedTest(name = "{0} leaves out {1} bytes")
    @CsvSource(
        // The two recognisers and their characters (30075032), and manga-ocr's encoder, decoder and vocabulary
        // (116619829)
        "phone, 30075032",
        "same, 146694861",
        "ai, 146694861",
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
        state: ModelsState,
    ) {
        val states = runs.orEmpty().split(';').filter { it.isNotEmpty() }.map(WorkInfo.State::valueOf)

        pageModelsState(ready, states) shouldBe state
    }

    @Test
    fun `Check readings needs the recognisers and manga-ocr`() {
        models().checkMissingBytes() shouldBe 146_694_861L
    }

    // A check set up before Korean's recogniser came keeps checking the other pages; only Korean ones wait on it
    @ParameterizedTest(name = "{0} missing: ready {1}, Korean unchecked {2}")
    @CsvSource(
        "nothing, true, false",
        "KOREAN_RECOGNISER, true, true",
        "KOREAN_RECOGNISER_CHARACTERS, true, true",
        "TEXT_RECOGNISER, false, false",
        "MANGA_OCR_DECODER, false, false",
    )
    fun `Check readings runs without Korean's recogniser, which only Korean pages wait on`(
        missing: String,
        ready: Boolean,
        koreanUnchecked: Boolean,
    ) {
        val models = models()
        PageModel.entries.filter { it.name != missing }.forEach { model ->
            models.fileOf(model).apply { parentFile.mkdirs() }.let {
                java.io.RandomAccessFile(it, "rw").use { f -> f.setLength(model.bytes) }
            }
        }

        (models.checksReady() to models.koreanCheckMissing()) shouldBe (ready to koreanUnchecked)
    }

    // Read once, as a tap planning a chapter asks: models landing since are seen only once read again, as a download
    // or a delete does on its way out
    @ParameterizedTest(name = "read again {0}: ready {1}")
    @CsvSource("false, false", "true, true")
    fun `whether checks run is read from the disk once, and again only after the models change`(
        readAgain: Boolean,
        ready: Boolean,
    ) {
        val models = models()
        val _ = models.checksReady()
        PageModel.entries.forEach { model ->
            models.fileOf(model).apply { parentFile.mkdirs() }.let {
                java.io.RandomAccessFile(it, "rw").use { f -> f.setLength(model.bytes) }
            }
        }
        mapOf(true to models::refreshCheckFiles, false to {}).getValue(readAgain)()

        models.checksReady() shouldBe ready
    }

    @Test
    fun `deleting the models turns off both switches that would fetch them again, and deletes them`() = runTest {
        mockkObject(PageModelWorker.Companion)
        try {
            coEvery { PageModelWorker.stop(any()) } just Runs
            val preferences = TranslationPreferences(EmittingPreferenceStore())
            preferences.translateMangaPages().set(true)
            preferences.pageCheckReadings().set(true)
            val context = mockk<Context> { every { noBackupFilesDir } returns dir }
            val models = PageModels(context, { mockk() }, preferences)
            val kept = models.fileOf(PageModel.entries.first()).apply { parentFile.mkdirs() }.apply { writeText("x") }

            models.delete()

            preferences.translateMangaPages().get() shouldBe false
            preferences.pageCheckReadings().get() shouldBe false
            kept.exists() shouldBe false
        } finally {
            unmockkObject(PageModelWorker.Companion)
        }
    }

    private fun models(): PageModels {
        val context = mockk<Context> { every { noBackupFilesDir } returns dir }
        return PageModels(context, { mockk() }, TranslationPreferences(EmittingPreferenceStore()))
    }
}
