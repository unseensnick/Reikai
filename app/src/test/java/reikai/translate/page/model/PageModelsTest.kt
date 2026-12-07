package reikai.translate.page.model

import android.content.Context
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import reikai.domain.translate.TranslationPreferences
import reikai.presentation.recents.EmittingPreferenceStore
import java.io.File

/** What a reader needs on the device: manga-ocr only for the phone's own reader, since an engine reads the text. */
class PageModelsTest {

    @TempDir
    lateinit var dir: File

    @ParameterizedTest(name = "{0} leaves out {1} bytes")
    @CsvSource(
        // manga-ocr's encoder, decoder and vocabulary
        "phone, 0",
        "same, 116619829",
        "ai, 116619829",
    )
    fun `the bytes to fetch are the models the reader needs`(reader: String, leftOut: Long) {
        val context = mockk<Context> { every { noBackupFilesDir } returns dir }
        val models = PageModels(context, { mockk() }, TranslationPreferences(EmittingPreferenceStore()))

        PageModel.entries.sumOf { it.bytes } - models.missingBytes(reader) shouldBe leftOut
    }
}
