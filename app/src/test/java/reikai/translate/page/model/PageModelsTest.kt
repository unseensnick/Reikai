package reikai.translate.page.model

import android.content.Context
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import reikai.domain.translate.TranslationPreferences
import reikai.presentation.recents.EmittingPreferenceStore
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
        // The recogniser and its characters (16608794), and manga-ocr's encoder, decoder and vocabulary (116619829)
        "phone, 16608794",
        "same, 133228623",
        "ai, 133228623",
    )
    fun `the bytes to fetch are the models the reader needs`(reader: String, leftOut: Long) {
        PageModel.entries.sumOf { it.bytes } - models().missingBytes(reader) shouldBe leftOut
    }

    @Test
    fun `Check readings needs the recogniser and manga-ocr`() {
        models().checkMissingBytes() shouldBe 133_228_623L
    }

    private fun models(): PageModels {
        val context = mockk<Context> { every { noBackupFilesDir } returns dir }
        return PageModels(context, { mockk() }, TranslationPreferences(EmittingPreferenceStore()))
    }
}
