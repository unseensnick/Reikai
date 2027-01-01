package reikai.storage

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.hippo.unifile.UniFile
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import reikai.storage.FakeSafProvider.ChildListingFault
import java.io.File
import java.io.IOException

/** Each storage primitive over the picked-folder path, healthy and under the faults a provider can show. */
@RunWith(RobolectricTestRunner::class)
class LocalFilesPrimitivesTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private lateinit var series: File

    @Before
    fun setUp() {
        FakeSafProvider.install(context, tmp.root)
        series = tmp.newFolder("Reikai", "Series")
        File(series, "a.cbz").writeText("aaa")
        File(series, "b.cbz").writeText("bbbb")
    }

    private fun picked(folder: File = series, authority: String = FakeSafProvider.EXTERNAL_STORAGE): UniFile =
        FakeSafProvider.picked(context, folder, authority)

    private fun names() = series.list()!!.sorted()

    // deleteUnwritten

    private fun unwritten(content: String, dated: Long): Boolean {
        val file = File(series, "new.epub").apply {
            writeText(content)
            check(setLastModified(dated))
        }
        val deleted = deleteUnwritten(context, picked().findFile("new.epub")!!.uri, since = PICKED)
        file.exists() shouldBe !deleted
        return deleted
    }

    /** The picker can hand back a file the user already had, even an empty one. */
    @Test
    fun `deleteUnwritten deletes only an empty file the picker made`() {
        listOf(
            unwritten("", PICKED + 5_000),
            unwritten("", PICKED - 1_000),
            unwritten("", PICKED - 10_000),
            unwritten("x", PICKED + 5_000),
        ) shouldBe listOf(true, true, false, false)
    }

    @Test
    fun `deleteUnwritten leaves a file its provider gives no size for`() {
        FakeSafProvider.unsizedDocuments += File(series, "new.epub")

        unwritten("x", PICKED + 5_000) shouldBe false
    }

    @Test
    fun `deleteUnwritten leaves a file its provider cannot answer for`() {
        val file = File(series, "new.epub").apply { writeText("") }
        val uri = picked().findFile("new.epub")!!.uri
        FakeSafProvider.failingDocuments += file

        deleteUnwritten(context, uri, since = PICKED) shouldBe false
        file.exists() shouldBe true
    }

    // findOrMakeFolder

    /** The device's provider answers a failed lookup as absent; a folder made over it would land on "Sub (1)". */
    @Test
    fun `findOrMakeFolder finds a folder whose own lookup fails by the listing`() {
        File(series, "Sub").mkdir()
        FakeSafProvider.failingDocuments += File(series, "Sub")

        picked().findOrMakeFolder(context, "Sub")?.name shouldBe "Sub"
        names() shouldBe listOf("Sub", "a.cbz", "b.cbz")
    }

    /** Another caller makes the folder between the listing and the make, so the provider dodges this one. */
    @Test
    fun `findOrMakeFolder hands back the folder another caller made first`() {
        FakeSafProvider.beforeCreate = { File(series, "Sub").mkdir() }

        picked().findOrMakeFolder(context, "Sub")?.name shouldBe "Sub"
        names() shouldBe listOf("Sub", "a.cbz", "b.cbz")
    }

    @Test
    fun `findOrMakeFolder makes nothing past a listing it cannot trust`() {
        FakeSafProvider.listingFault = { ChildListingFault.Throw }

        picked().findOrMakeFolder(context, "Sub") shouldBe null
        names() shouldBe listOf("a.cbz", "b.cbz")
    }

    // createNew

    @Test
    fun `createNew makes an empty file under the asked name`() {
        val made = picked().createNew(context, "c.txt")

        (made.name to File(series, "c.txt").length()) shouldBe ("c.txt" to 0L)
    }

    @Test
    fun `createNew refuses a name the folder holds in another letter case`() {
        shouldThrow<FileExistsException> { picked().createNew(context, "A.CBZ") }

        names() shouldBe listOf("a.cbz", "b.cbz")
    }

    @Test
    fun `createNew refuses to create past a listing it cannot trust`() {
        FakeSafProvider.childListingFaults += ChildListingFault.Throw

        shouldThrow<FolderUnreadableException> { picked().createNew(context, "c.txt") }

        names() shouldBe listOf("a.cbz", "b.cbz")
    }

    /** Another writer lands the name between the listing and the create: the provider dodges to "c (1).txt". */
    @Test
    fun `createNew deletes a dodged numbered file and fails`() {
        FakeSafProvider.beforeCreate = { File(series, "c.txt").writeText("theirs") }

        shouldThrow<FileExistsException> { picked().createNew(context, "c.txt") }

        (names() to File(series, "c.txt").readText()) shouldBe (listOf("a.cbz", "b.cbz", "c.txt") to "theirs")
    }

    /** A folder has no extension, so a dot in its name must not read the dodge as the same name. */
    @Test
    fun `createNew deletes a dodged numbered folder whose name has a dot and fails`() {
        FakeSafProvider.beforeCreate = { File(series, "Dr. Stone").mkdirs() }

        shouldThrow<FileExistsException> { picked().createNew(context, "Dr. Stone", directory = true) }

        names() shouldBe listOf("Dr. Stone", "a.cbz", "b.cbz")
    }

    /** The same race on a provider that answers a taken name with the existing document. */
    @Test
    fun `createNew refuses a document the provider handed back with bytes in it`() {
        FakeSafProvider.createReturnsExisting = true
        FakeSafProvider.beforeCreate = { File(series, "c.txt").writeText("theirs") }

        shouldThrow<FileExistsException> { picked().createNew(context, "c.txt") }

        File(series, "c.txt").readText() shouldBe "theirs"
    }

    @Test
    fun `createNew refuses a folder the provider handed back with entries in it`() {
        FakeSafProvider.createReturnsExisting = true
        FakeSafProvider.beforeCreate = { File(series, "Vol 2/page.jpg").apply { parentFile!!.mkdirs() }.writeText("p") }

        shouldThrow<FileExistsException> { picked().createNew(context, "Vol 2", directory = true) }

        File(series, "Vol 2/page.jpg").exists() shouldBe true
    }

    // writeInFlight

    /** A provider that stops answering fails the write and the file's own query alike, which reads as "not a file". */
    @Test
    fun `writeInFlight deletes its file when the write fails and the file's own query fails too`() {
        FakeSafProvider.onCall = { call, target ->
            if (call == "openDocument" && target.name == "c.txt$IN_FLIGHT_SUFFIX") {
                FakeSafProvider.failingDocuments += target
                throw IOException("gone")
            }
        }

        val _ = runCatching { picked().writeInFlight(context, "c.txt") { it.write(1) } }

        names() shouldBe listOf("a.cbz", "b.cbz")
    }

    // replace

    @Test
    fun `replace writes a smaller file in the earlier one's place and leaves nothing beside it`() {
        val _ = picked().replace(context, "b.cbz") { it.write("X".toByteArray()) }

        (File(series, "b.cbz").readText() to names()) shouldBe ("X" to listOf("a.cbz", "b.cbz"))
    }

    @Test
    fun `replace clears an in-flight file a killed write left in another letter case`() {
        File(series, "B.cbz_tmp").writeText("half of an attempt under the old case")

        val _ = picked().replace(context, "b.cbz") { it.write("X".toByteArray()) }

        (File(series, "b.cbz").readText() to names()) shouldBe ("X" to listOf("a.cbz", "b.cbz"))
    }

    @Test
    fun `replace keeps the earlier file when the write fails`() {
        shouldThrow<IOException> { picked().replace(context, "b.cbz") { throw IOException("cut") } }

        (File(series, "b.cbz").readText() to names()) shouldBe ("bbbb" to listOf("a.cbz", "b.cbz"))
    }

    @Test
    fun `replace writes a new name as that name`() {
        val made = picked().replace(context, "c.txt") { it.write("c".toByteArray()) }

        (made.name to File(series, "c.txt").readText()) shouldBe ("c.txt" to "c")
    }

    @Test
    fun `replace takes the earlier file's place in any letter case`() {
        val _ = picked().replace(context, "B.CBZ") { it.write("X".toByteArray()) }

        names() shouldBe listOf("B.CBZ", "a.cbz")
    }

    /** The earlier file steps aside as "B.CBZ.old", a name the disk already holds as "b.cbz.old". */
    @Test
    fun `replace in another letter case steps aside past an old file held in any case`() {
        FakeSafProvider.caseBlind = true
        File(series, "b.cbz.old").writeText("older")

        val _ = picked().replace(context, "B.CBZ") { it.write("X".toByteArray()) }

        names() shouldBe listOf("B.CBZ", "a.cbz", "b.cbz.old")
    }

    @Test
    fun `replace reuses the in-flight name a killed write left`() {
        File(series, "b.cbz_tmp").writeText("half of a much longer earlier attempt")

        val _ = picked().replace(context, "b.cbz") { it.write("X".toByteArray()) }

        (File(series, "b.cbz").readText() to names()) shouldBe ("X" to listOf("a.cbz", "b.cbz"))
    }

    /** Another writer takes the name between the write and the rename: theirs stays, ours goes. */
    @Test
    fun `replace of a new name taken meanwhile keeps the other writer's file and fails`() {
        FakeSafProvider.beforeRename = { File(series, "c.txt").takeUnless { it.exists() }?.writeText("theirs") }

        shouldThrow<IOException> { picked().replace(context, "c.txt") { it.write("ours".toByteArray()) } }

        (File(series, "c.txt").readText() to names()) shouldBe ("theirs" to listOf("a.cbz", "b.cbz", "c.txt"))
    }

    @Test
    fun `replace refuses to write past a listing it cannot trust`() {
        FakeSafProvider.childListingFaults += ChildListingFault.Short(1)

        shouldThrow<FolderUnreadableException> { picked().replace(context, "b.cbz") { it.write("X".toByteArray()) } }

        (File(series, "b.cbz").readText() to names()) shouldBe ("bbbb" to listOf("a.cbz", "b.cbz"))
    }

    // writeLocalCover

    /** The provider writes plain "w" in place, which kept a bigger old cover's tail. */
    @Test
    fun `writeLocalCover leaves none of a bigger old cover behind`() {
        File(series, "cover.jpg").writeBytes(ByteArray(64) { 7 })

        val _ = writeLocalCover(context, picked(), byteArrayOf(1).inputStream())

        File(series, "cover.jpg").readBytes().toList() shouldBe listOf<Byte>(1)
    }

    // rename

    @Test
    fun `rename moves the file and reports success`() {
        val file = picked().findFile("a.cbz")!!

        (file.rename("z.cbz") to names()) shouldBe (true to listOf("b.cbz", "z.cbz"))
    }

    @Test
    fun `rename onto a taken name is put back and reported failed`() {
        val file = picked().findFile("a.cbz")!!

        (file.rename("b.cbz") to names()) shouldBe (false to listOf("a.cbz", "b.cbz"))
    }

    /** Another writer takes the old name while the rename is dodged: the put back is dodged too, and false says so. */
    @Test
    fun `rename that cannot be put back reports failed and the file names where it stayed`() {
        val file = picked().findFile("a.cbz")!!
        FakeSafProvider.beforeRename = { File(series, "a.cbz").takeUnless { it.exists() }?.writeText("theirs") }

        listOf(file.rename("b.cbz"), file.name, names()) shouldBe
            listOf(false, "a (1).cbz", listOf("a (1).cbz", "a.cbz", "b.cbz"))
    }

    @Test
    fun `rename changes letter case alone`() {
        val file = picked().findFile("a.cbz")!!

        (file.rename("A.cbz") to names()) shouldBe (true to listOf("A.cbz", "b.cbz"))
    }

    /** The library's own create hands back a folder already there, and a listing can hide all it holds. */
    @Test
    fun `createNew refuses a folder its parent's listing hid, however empty it reads`() {
        FakeSafProvider.listingFault = { parent ->
            if (parent == series) ChildListingFault.Short(0) else ChildListingFault.Without("Series")
        }

        shouldThrow<FileExistsException> {
            picked(File(tmp.root, "Reikai")).createNew(context, "Series", directory = true)
        }
    }

    // deletes

    @Test
    fun `deleteFile refuses a folder`() {
        val deleted = picked(File(tmp.root, "Reikai")).findFile("Series")!!.deleteFile()

        (deleted to series.exists()) shouldBe (false to true)
    }

    /** A failed document query reads as "not a folder" and as "not a file" alike; only the second refuses. */
    @Test
    fun `deleteFile refuses a folder whose own query fails`() {
        val folder = picked(File(tmp.root, "Reikai")).findFile("Series")!!
        FakeSafProvider.failingDocuments += series

        val _ = folder.deleteFile()

        names() shouldBe listOf("a.cbz", "b.cbz")
    }

    /** The font and novel chapter deletes call it with nothing to catch a throw, so a hiccup must not crash them. */
    @Test
    fun `deleteFile answers false for a file whose own query fails, and deletes nothing`() {
        val file = picked(File(tmp.root, "Reikai")).findFile("Series")!!.findFile("a.cbz")!!
        FakeSafProvider.failingDocuments += File(series, "a.cbz")

        file.deleteFile() to names() shouldBe (false to listOf("a.cbz", "b.cbz"))
    }

    @Test
    fun `deleteIfEmpty deletes nothing past a failed listing`() {
        FakeSafProvider.childListingFaults += ChildListingFault.Throw

        (picked().deleteIfEmpty(context) to series.exists()) shouldBe (false to true)
    }

    @Test
    fun `deleteIfEmpty deletes nothing past a short listing`() {
        FakeSafProvider.childListingFaults += ChildListingFault.Short(0)

        (picked().deleteIfEmpty(context) to series.exists()) shouldBe (false to true)
    }

    @Test
    fun `deleteIfEmpty keeps a folder with files in it`() {
        (picked().deleteIfEmpty(context) to series.exists()) shouldBe (false to true)
    }

    @Test
    fun `deleteIfEmpty deletes a folder holding only hidden markers`() {
        File(series, "a.cbz").delete()
        File(series, "b.cbz").delete()
        File(series, ".nomedia").writeText("")

        (picked().deleteIfEmpty(context) to series.exists()) shouldBe (true to false)
    }

    /** Hidden like a marker, but it is a chapter a killed rename left, and the delete is recursive. */
    @Test
    fun `deleteIfEmpty keeps a folder holding a file a killed rename left at its hop name`() {
        File(series, "a.cbz").renameTo(File(series, hopName("A.cbz")))
        File(series, "b.cbz").delete()

        (picked().deleteIfEmpty(context) to series.exists()) shouldBe (false to true)
    }

    // copyVerified

    @Test
    fun `copyVerified copies a folder with everything in it`() {
        val target = tmp.newFolder("Reikai", "Target")

        val _ = picked(target).copyVerified(context, picked(), "Series")

        File(target, "Series").list()!!.sorted() shouldBe listOf("a.cbz", "b.cbz")
    }

    @Test
    fun `copyVerified fails and leaves no copy when the source lists short`() {
        val target = tmp.newFolder("Reikai", "Target")
        FakeSafProvider.faultedFolder = series
        FakeSafProvider.childListingFaults += ChildListingFault.Short(1)

        shouldThrow<FolderUnreadableException> { picked(target).copyVerified(context, picked(), "Series") }

        target.list()!!.toList() shouldBe emptyList()
    }

    /** On a provider whose lookup goes by listing, a failed listing used to make createFile a second file. */
    @Test
    fun `createNew on another provider refuses to create past a failed listing`() {
        FakeSafProvider.install(context, tmp.root, FakeSafProvider.OTHER)
        FakeSafProvider.childListingFaults += ChildListingFault.Throw

        shouldThrow<FolderUnreadableException> { picked(authority = FakeSafProvider.OTHER).createNew(context, "a.cbz") }

        names() shouldBe listOf("a.cbz", "b.cbz")
    }

    // replaceFile

    @Test
    fun `a replacement that cannot take the name leaves the old file where it was`() {
        val replacement = mockk<UniFile> {
            every { name } returns "a.cbz.part"
            every { renameTo(any()) } returns false
        }

        val _ = replaceFile(picked().findFile("a.cbz")!!, replacement, "a.cbz", "a.cbz.old")

        File(series, "a.cbz").readText() shouldBe "aaa"
    }

    @Test
    fun `replace refuses a folder under the name, which it would leave renamed`() {
        File(series, "c.cbz").mkdir()

        shouldThrow<FileExistsException> { picked().replace(context, "c.cbz") { it.write("c".toByteArray()) } }
        File(series, "c.cbz").isDirectory shouldBe true
    }

    @Test
    fun `a set-aside file on a picked folder goes back under its name`() {
        File(series, "c.json.old").writeText("old")

        val _ = recoverSetAside(picked().list(context))

        (names() to File(series, "c.json").readText()) shouldBe (listOf("a.cbz", "b.cbz", "c.json") to "old")
    }

    @Test
    fun `a set-aside file whose rename back is refused is not deleted`() {
        File(series, "c.json.old").writeText("old")
        FakeSafProvider.onCall =
            { call, target -> if (call == "renameDocument") error("rename refused: ${target.name}") }

        val _ = recoverSetAside(picked().list(context))

        names() shouldBe listOf("a.cbz", "b.cbz", "c.json.old")
    }

    // A plain listing that came back short would show the aside alone and bring it back beside the real cover
    @Test
    fun `a cover set aside is brought back only past a listing proven whole`() {
        File(series, "cover.png").writeText("png")
        File(series, "cover.jpg.old").writeText("jpg")
        FakeSafProvider.faultedFolder = series
        FakeSafProvider.childListingFaults += ChildListingFault.Short(3)

        val found = picked().findLocalCover(context)

        (found?.name to names()) shouldBe ("cover.png" to listOf("a.cbz", "b.cbz", "cover.jpg.old", "cover.png"))
    }

    private companion object {
        const val PICKED = 1_700_000_000_000L
    }
}
