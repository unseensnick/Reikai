package tachiyomi.source.local

import androidx.test.core.app.ApplicationProvider
import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.source.model.SManga
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.spyk
import io.mockk.unmockkStatic
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import mihon.core.archive.ArchiveReader
import mihon.core.archive.archiveReader
import nl.adaptivity.xmlutil.serialization.XML
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import reikai.domain.chapter.NoLocalVolumes
import reikai.domain.local.LocalSeriesLocks
import tachiyomi.domain.storage.service.StorageManager
import tachiyomi.source.local.io.LocalSourceFileSystem
import java.io.File
import java.io.IOException
import java.io.InputStream

/** A local series' details read from the ComicInfo.xml its chapter archives carry. */
@RunWith(RobolectricTestRunner::class)
class LocalSourceComicInfoTest {

    private val context = ApplicationProvider.getApplicationContext<android.app.Application>()
    private val root = File(context.cacheDir, "local-comicinfo").apply {
        deleteRecursively()
        mkdirs()
    }
    private val series = File(root, "Saga").apply { mkdirs() }

    /** What each archive answers for its ComicInfo.xml, by name; an archive missing here cannot be read. */
    private val comicInfo = mutableMapOf<String, () -> InputStream>()

    @Before
    fun readArchivesInMemory() {
        mockkStatic("mihon.core.archive.UniFileExtensionsKt")
        every { any<UniFile>().archiveReader(any()) } answers {
            val open = comicInfo[firstArg<UniFile>().name] ?: throw IOException("Unreadable archive")
            mockk<ArchiveReader>(relaxUnitFun = true) { every { getInputStream(COMIC_INFO_FILE) } answers { open() } }
        }
    }

    @After
    fun tearDown() {
        unmockkStatic("mihon.core.archive.UniFileExtensionsKt")
        root.deleteRecursively()
    }

    /** Refreshes the series' details over its [archives], listed in this order. */
    private suspend fun refresh(vararg archives: String): SManga {
        val files = archives.map { File(series, it).apply { writeBytes(byteArrayOf(1)) } }
        val listed = spyk(UniFile.fromFile(series)!!) {
            every { listFiles() } answers { files.map { UniFile.fromFile(it)!! }.toTypedArray() }
        }
        val base = spyk(UniFile.fromFile(root)!!) { every { findFile("Saga") } returns listed }
        val source = LocalSource(
            context,
            LocalSourceFileSystem(mockk<StorageManager> { every { getLocalSourceDirectory() } returns base }),
            mockk(relaxed = true),
            Json,
            XML.v1 {},
            NoLocalVolumes,
            LocalSeriesLocks(NoLocalVolumes).apply { open() },
        )
        val saga = SManga.create().apply {
            url = "Saga"
            title = "Saga"
        }
        return source.getMangaUpdate(saga, emptyList(), fetchDetails = true, fetchChapters = false).manga()
    }

    @Test
    fun `an unreadable archive does not stop the next one's ComicInfo being read`() = runTest {
        comicInfo["2.cbz"] = { WRITER.byteInputStream() }

        refresh("1.cbz", "2.cbz").author shouldBe "Author A"
    }

    /** A .noxml stops every later scan, so it waits for one that read every archive. */
    @Test
    fun `a scan that could not read an archive leaves the series to be scanned again`() = runTest {
        val _ = refresh("1.cbz")

        File(series, ".noxml").exists() shouldBe false
    }

    /** A later refresh reads ComicInfo.xml before any archive, so a cut-off copy would stand for good. */
    @Test
    fun `a ComicInfo copy that fails partway leaves no ComicInfo xml behind`() = runTest {
        comicInfo["1.cbz"] = {
            object : InputStream() {
                private var sent = 0

                override fun read(): Int = if (sent++ < 16) WRITER[sent - 1].code else throw IOException("cut off")
            }
        }

        val _ = refresh("1.cbz")

        File(series, COMIC_INFO_FILE).exists() shouldBe false
    }

    private companion object {
        const val COMIC_INFO_FILE = "ComicInfo.xml"
        const val WRITER = """<?xml version="1.0" encoding="utf-8"?><ComicInfo><Writer>Author A</Writer></ComicInfo>"""
    }
}
