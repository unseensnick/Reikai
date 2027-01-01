package reikai.data.download

import com.hippo.unifile.UniFile
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import reikai.util.stubUniFileStatics
import reikai.util.unstubUniFileStatics
import java.io.File
import java.io.IOException

/**
 * A manga chapter whose pages are all in takes its final name, as an archive or as its folder. Whatever goes
 * wrong there, the pages stay where the next try resumes from. The archive here is a list of its file names.
 */
class FinishedChapterFolderTest {

    @TempDir
    lateinit var series: File

    private val pages by lazy { File(series, "Ch 1_tmp") }

    @BeforeEach
    fun setUp() {
        stubUniFileStatics()
        pages.mkdirs()
        listOf("001.jpg", "002__001.jpg", "002__002.jpg", "010.jpg", "ComicInfo.xml").forEach {
            File(pages, it).writeText(it)
        }
    }

    @AfterEach
    fun tearDown() = unstubUniFileStatics()

    @Test
    fun `an archive holds every page in reading order and replaces the folder`() {
        place()

        File(series, "Ch 1.cbz").readLines() shouldBe
            listOf("001.jpg", "002__001.jpg", "002__002.jpg", "010.jpg", "ComicInfo.xml")
        series.list()!!.toList() shouldBe listOf("Ch 1.cbz")
    }

    @Test
    fun `a listing that comes back short as the archive is made keeps the pages and makes none`() {
        val short = UniFile.fromFile(pages)!!.listFiles()!!.filter { it.name != "010.jpg" }.toTypedArray()

        val _ = shouldThrow<IOException> { place(folder = folder { every { listFiles() } returns short }) }

        series.list()!!.toList() shouldBe listOf("Ch 1_tmp")
        pages.list()!!.size shouldBe 5
    }

    @Test
    fun `a listing that fails as the archive is made keeps the pages and makes none`() {
        val _ = shouldThrow<IOException> { place(folder = folder { every { listFiles() } returns null }) }

        series.list()!!.toList() shouldBe listOf("Ch 1_tmp")
    }

    @Test
    fun `an archive that fails to write keeps the pages and leaves nothing behind`() {
        val _ = shouldThrow<IOException> { place(archive = { _, _ -> throw IOException("disk full") }) }

        series.list()!!.toList() shouldBe listOf("Ch 1_tmp")
    }

    @Test
    fun `an archive that cannot take its name keeps the pages and leaves nothing behind`() {
        val seriesFolder = spyk(UniFile.fromFile(series)!!) {
            every { createFile(any()) } answers {
                spyk(callOriginal()!!) { every { renameTo(any()) } returns false }
            }
        }

        val _ = shouldThrow<IOException> { place(seriesFolder = seriesFolder) }

        series.list()!!.toList() shouldBe listOf("Ch 1_tmp")
    }

    @Test
    fun `an archive a killed try left half written is made again`() {
        File(series, "Ch 1.cbz_tmp").writeText("half")
        var found = -1L

        place(archive = { zip, _ -> found = zip.length() })

        found shouldBe 0L
        series.list()!!.toList() shouldBe listOf("Ch 1.cbz")
    }

    /** A chapter can be titled like another's archive, and its pages wait under the name the archive is written to. */
    @Test
    fun `archiving keeps the pages of a chapter named like the archive`() {
        val other = File(series, "Ch 1.cbz_tmp/001.jpg")
        other.parentFile!!.mkdirs()
        other.writeText("page")

        val _ = shouldThrow<IOException> { place() }

        other.exists() shouldBe true
        pages.exists() shouldBe true
    }

    @Test
    fun `without an archive the folder takes the chapter's name`() {
        place(archive = null)

        series.list()!!.toList() shouldBe listOf("Ch 1")
        File(series, "Ch 1").list()!!.size shouldBe 5
    }

    @Test
    fun `a folder that cannot take the chapter's name fails the download`() {
        val _ = shouldThrow<IOException> {
            place(folder = folder { every { renameTo(any()) } returns false }, archive = null)
        }

        series.list()!!.toList() shouldContainExactlyInAnyOrder listOf("Ch 1_tmp")
    }

    @ParameterizedTest
    @ValueSource(strings = ["ComicInfo.xml", ".nomedia", "003.tmp", "002__002.jpg"])
    fun `a file that is not a page of its own is not counted as one`(name: String) {
        val files = listOf("001.jpg", "002__001.jpg", name).map {
            mockk<UniFile> { every { this@mockk.name } returns it }
        }

        FinishedChapterFolder.countPages(files) shouldBe 2
    }

    private fun folder(stub: UniFile.() -> Unit): UniFile = spyk(UniFile.fromFile(pages)!!).apply(stub)

    private fun place(
        seriesFolder: UniFile = UniFile.fromFile(series)!!,
        folder: UniFile = UniFile.fromFile(pages)!!,
        archive: ((UniFile, List<UniFile>) -> Unit)? = { zip, files ->
            zip.openOutputStream().use { out -> out.write(files.joinToString("\n") { it.name!! }.toByteArray()) }
        },
    ) = FinishedChapterFolder.place(mockk(relaxed = true), seriesFolder, "Ch 1", folder, pageCount = 3, archive)
}
