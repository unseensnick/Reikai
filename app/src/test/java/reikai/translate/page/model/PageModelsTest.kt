package reikai.translate.page.model

import android.content.Context
import androidx.work.WorkInfo
import eu.kanade.tachiyomi.network.NetworkHelper
import io.kotest.matchers.shouldBe
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import reikai.domain.translate.TranslationPreferences
import reikai.presentation.recents.EmittingPreferenceStore
import reikai.translate.ModelsState
import reikai.translate.TranslationPlanning.PageReaderSetup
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
    ) = runTest {
        val models = models()
        PageModel.entries.filter { it.name != missing }.forEach { model ->
            models.fileOf(model).apply { parentFile.mkdirs() }.let {
                java.io.RandomAccessFile(it, "rw").use { f -> f.setLength(model.bytes) }
            }
        }

        val onDisk = models.onDisk.first()

        (onDisk.checksReady to onDisk.koreanCheckMissing) shouldBe (ready to koreanUnchecked)
    }

    // Read once, as a tap planning a chapter asks, so the tap reads memory; a download or a delete reads it again
    @Test
    fun `whether checks run is read from the disk once, not on every ask`() {
        val models = models()
        val before = models.checksReady()
        models.landAll()

        (before to models.checksReady()) shouldBe (false to false)
    }

    // The settings row asks before the models land; a run that ends any way at all, the user's Cancel included,
    // leaves what it landed seen by the next tap's plan
    @ParameterizedTest(name = "cancelled {0}")
    @CsvSource("false", "true")
    fun `whether checks run is read again once a download ends, cancelled or not`(cancelled: Boolean) = runTest {
        lateinit var run: Job
        val models = models {
            landAll()
            if (cancelled) run.cancel()
        }
        val before = models.checksReady()

        run = launch { val _ = models.fetch(PageReaderSetup.Phone) { _, _ -> } }
        run.join()

        (before to models.checksReady()) shouldBe (false to true)
    }

    @Test
    fun `whether checks run is read again once the models are deleted`() = runTest {
        mockkObject(PageModelWorker.Companion)
        try {
            coEvery { PageModelWorker.stop(any()) } just Runs
            val models = models()
            models.landAll()
            val before = models.checksReady()

            models.delete()

            (before to models.checksReady()) shouldBe (true to false)
        } finally {
            unmockkObject(PageModelWorker.Companion)
        }
    }

    // A delete with no download under way moves no run, so only the folder can tell the queue and the plan
    @Test
    fun `what waits on the models sees them deleted with no download under way`() = runTest {
        mockkObject(PageModelWorker.Companion)
        try {
            every { PageModelWorker.runs(any()) } returns flowOf(emptyList())
            coEvery { PageModelWorker.stop(any()) } just Runs
            val models = models()
            models.landAll()
            val seen = Channel<ModelsState>(Channel.UNLIMITED)
            val watching = launch { models.state.collect(seen::send) }
            val before = seen.receive()

            models.delete()

            (before to seen.receive()) shouldBe (ModelsState.READY to ModelsState.MISSING)
            watching.cancel()
        } finally {
            unmockkObject(PageModelWorker.Companion)
        }
    }

    @Test
    fun `deleting the models turns off both switches, stops a download, then deletes them`() = runTest {
        mockkObject(PageModelWorker.Companion)
        try {
            // Whether the models were still there as the download was stopped, which could write one back after them
            val stoppedBefore = mutableListOf<Boolean>()
            lateinit var kept: File
            coEvery { PageModelWorker.stop(any()) } answers { stoppedBefore += kept.exists() }
            val preferences = TranslationPreferences(EmittingPreferenceStore())
            preferences.translateMangaPages().set(true)
            preferences.pageCheckReadings().set(true)
            val context = mockk<Context> { every { noBackupFilesDir } returns dir }
            val models = PageModels(context, { mockk() }, preferences)
            kept = models.fileOf(PageModel.entries.first()).apply { parentFile.mkdirs() }.apply { writeText("x") }

            models.delete()

            preferences.translateMangaPages().get() shouldBe false
            preferences.pageCheckReadings().get() shouldBe false
            kept.exists() shouldBe false
            stoppedBefore shouldBe listOf(true)
        } finally {
            unmockkObject(PageModelWorker.Companion)
        }
    }

    /** Page models whose every request runs [served] and then finds nothing, so a test lands the files itself. */
    private fun models(served: PageModels.() -> Unit = {}): PageModels {
        val context = mockk<Context> { every { noBackupFilesDir } returns dir }
        lateinit var models: PageModels
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            models.served()
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(404).message("Not Found")
                .body("".toResponseBody()).build()
        }.build()
        val network = mockk<NetworkHelper> { every { this@mockk.client } returns client }
        models = PageModels(context, { network }, TranslationPreferences(EmittingPreferenceStore()))
        return models
    }

    private fun PageModels.landAll() = PageModel.entries.forEach { model ->
        fileOf(model).apply { parentFile.mkdirs() }.let {
            java.io.RandomAccessFile(it, "rw").use { f -> f.setLength(model.bytes) }
        }
    }
}
