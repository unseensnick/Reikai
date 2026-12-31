package eu.kanade.tachiyomi.data.export

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import reikai.domain.library.LibraryExportRow
import reikai.storage.FakeSafProvider

@RunWith(RobolectricTestRunner::class)
class LibraryExporterTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val context = ApplicationProvider.getApplicationContext<Context>()

    @Test
    fun `exporting over a longer list leaves none of it behind`() = runTest {
        FakeSafProvider.install(context, tmp.root)
        val folder = tmp.newFolder("Exports")
        val list = folder.resolve("reikai_library.csv").apply { writeText("An earlier, much longer list") }

        LibraryExporter.exportToCsv(
            context = context,
            uri = FakeSafProvider.picked(context, folder).findFile(list.name)!!.uri,
            favorites = listOf(LibraryExportRow(title = "Title", author = null, artist = null)),
            options = LibraryExporter.ExportOptions(includeTitle = true, includeAuthor = false, includeArtist = false),
            onExportComplete = {},
        )

        list.readText() shouldBe "Title"
    }
}
