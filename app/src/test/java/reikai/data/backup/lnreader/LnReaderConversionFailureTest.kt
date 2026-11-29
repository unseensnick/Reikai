package reikai.data.backup.lnreader

import android.content.Context
import androidx.core.net.toUri
import androidx.test.core.app.ApplicationProvider
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.protobuf.ProtoBuf
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import reikai.data.backup.StagedRestoreFiles
import reikai.domain.novel.NovelPreferences
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** A conversion that fails partway leaves no half-written backup among the restore's staged copies. */
@RunWith(RobolectricTestRunner::class)
class LnReaderConversionFailureTest {

    @get:Rule
    val folder = TemporaryFolder()

    private val context = ApplicationProvider.getApplicationContext<Context>()

    @Test
    fun `a conversion that fails after it began writing leaves no file behind`() = runTest {
        val backup = folder.newFile("lnreader.zip").apply { writeBytes(lnReaderZip()) }
        // Read once the novels are written, so the failure lands with the converted file half done.
        val preferences = mockk<NovelPreferences> { every { installedPluginUrls() } throws IllegalStateException() }

        shouldThrow<IllegalStateException> {
            LnReaderBackupConverter(context, ProtoBuf, preferences, StagedRestoreFiles(context))
                .convertIfLnReader(backup.toUri())
        }

        File(context.noBackupFilesDir, "staged-restore").listFiles().orEmpty().toList() shouldBe emptyList()
    }

    private fun lnReaderZip(): ByteArray = java.io.ByteArrayOutputStream().also { bytes ->
        ZipOutputStream(bytes).use { zip ->
            listOf(
                "Version.json" to """{"appVersion":"2.2.0","formatVersion":2}""",
                "Plugins.json" to """[{"id":"royalroad","name":"Royal Road","url":"https://r/royalroad.js"}]""",
                "NovelAndChapters/1.json" to
                    """{"id":1,"path":"fiction/1","pluginId":"royalroad","inLibrary":true,"chapters":[]}""",
            ).forEach { (name, text) ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(text.encodeToByteArray())
                zip.closeEntry()
            }
        }
    }.toByteArray()
}
