package reikai.data.dedupe

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.util.storage.DiskUtil
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import reikai.storage.FakeSafProvider
import reikai.storage.FakeSafProvider.ChildListingFault
import java.io.File

/** The folder merge over a picked folder, where a listing can come back short without failing. */
@RunWith(RobolectricTestRunner::class)
class DownloadFolderMergeOnSafTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private lateinit var from: File
    private lateinit var into: File

    @Before
    fun setUp() {
        FakeSafProvider.install(context, tmp.root)
        mockkObject(DiskUtil)
        every { DiskUtil.getAvailableStorageSpace(any<UniFile>()) } returns Long.MAX_VALUE
        from = tmp.newFolder("Reikai", "Old")
        into = tmp.newFolder("Reikai", "New")
        File(from, "Ch 1/001.jpg").apply { parentFile!!.mkdirs() }.writeText("one")
        File(from, "Ch 1/002.jpg").writeText("two")
    }

    @After
    fun tearDown() = unmockkObject(DiskUtil)

    /** A short listing of the chapter fails the copy; the chapter is never deleted behind a short copy. */
    @Test
    fun `a chapter whose folder lists short is left in place, not deleted behind a short copy`() {
        FakeSafProvider.faultedFolder = File(from, "Ch 1")
        FakeSafProvider.childListingFaults +=
            listOf(ChildListingFault.Healthy, ChildListingFault.Healthy, ChildListingFault.Short(1))

        val carry = DownloadFolderMerge.merge(
            context,
            FakeSafProvider.picked(context, from),
            FakeSafProvider.picked(context, into),
        )

        (carry.finished to File(from, "Ch 1").list()!!.sorted() to into.list()!!.toList()) shouldBe
            (false to listOf("001.jpg", "002.jpg") to emptyList())
    }

    /** A downloaded chapter can be the only copy left, and a provider can hide the same page at every reading. */
    @Test
    fun `a page hidden from every listing of a merged chapter stays on disk, set aside`() {
        FakeSafProvider.listingFault = { ChildListingFault.Without("002.jpg") }

        DownloadFolderMerge.merge(context, FakeSafProvider.picked(context, from), FakeSafProvider.picked(context, into))

        val hidden = tmp.root.walk().single { it.name == "002.jpg" }
        listOf(File(into, "Ch 1").list()!!.toList(), hidden.readText(), hidden.parentFile!!.name) shouldBe
            listOf(listOf("001.jpg"), "two", ".moved-Ch 1")
    }

    @Test
    fun `a chapter listed whole moves with every page`() {
        val carry = DownloadFolderMerge.merge(
            context,
            FakeSafProvider.picked(context, from),
            FakeSafProvider.picked(context, into),
        )

        (carry.finished to File(into, "Ch 1").list()!!.sorted() to from.walk().filter { it.isFile }.count()) shouldBe
            (true to listOf("001.jpg", "002.jpg") to 0)
    }

    /**
     * A renamed source's caller records the rename only when this is true, so a copy that failed, as a short
     * listing does, keeps it unrecorded and the next launch tries the title again rather than hiding it for good.
     */
    @Test
    fun `a title move whose copy failed reports the title left and keeps it in place`() {
        FakeSafProvider.faultedFolder = File(from, "Ch 1")
        FakeSafProvider.childListingFaults +=
            listOf(ChildListingFault.Healthy, ChildListingFault.Healthy, ChildListingFault.Short(1))
        val root = FakeSafProvider.picked(context, tmp.root)

        val done = DownloadFolderMerge.moveTitles(context, root, root.findFile("Reikai")!!, "Renamed", listOf("Old"))

        (done to File(from, "Ch 1").list()!!.sorted()) shouldBe (false to listOf("001.jpg", "002.jpg"))
    }

    /** A failed listing reads as empty, which would report every chapter in the title as moved. */
    @Test
    fun `a title whose listing fails is left to move with every chapter in place`() {
        FakeSafProvider.faultedFolder = from
        FakeSafProvider.childListingFaults += ChildListingFault.Short(0)

        val carry = DownloadFolderMerge.merge(
            context,
            FakeSafProvider.picked(context, from),
            FakeSafProvider.picked(context, into),
        )

        (carry.finished to File(from, "Ch 1").list()!!.sorted()) shouldBe (false to listOf("001.jpg", "002.jpg"))
    }

    /** The first listing sizes the copy; the second is the one that decides the chapter. */
    @Test
    fun `a chapter folder whose listing fails is left to move`() {
        FakeSafProvider.faultedFolder = File(from, "Ch 1")
        FakeSafProvider.childListingFaults += listOf(ChildListingFault.Healthy, ChildListingFault.Short(0))

        val carry = DownloadFolderMerge.merge(
            context,
            FakeSafProvider.picked(context, from),
            FakeSafProvider.picked(context, into),
        )

        (carry.finished to File(from, "Ch 1").list()!!.sorted()) shouldBe (false to listOf("001.jpg", "002.jpg"))
    }

    /** Nothing in it can be lost, and counting it as left would retry it on every launch. */
    @Test
    fun `a chapter folder that is truly empty counts as done`() {
        File(from, "Ch 1").listFiles()!!.forEach(File::delete)

        DownloadFolderMerge.merge(
            context,
            FakeSafProvider.picked(context, from),
            FakeSafProvider.picked(context, into),
        ).finished shouldBe true
    }

    /** A folder whose listing shows [children] and which refuses every create. */
    private fun unmakeable(name: String, vararg children: UniFile) = mockk<UniFile> {
        every { this@mockk.name } returns name
        every { isDirectory } returns true
        every { uri } returns Uri.fromFile(File(tmp.root, name))
        every { listFiles() } returns arrayOf(*children)
        every { findFile(any()) } returns null
        every { createDirectory(any()) } returns null
    }

    @Test
    fun `a title move whose source folder cannot be made reports the titles left`() {
        DownloadFolderMerge.moveTitles(context, unmakeable("root"), mockk(), "Renamed", listOf("Old")) shouldBe false
    }

    @Test
    fun `a title move whose title folder cannot be made reports the title left`() {
        val source = unmakeable("Reikai", unmakeable("Old"))

        DownloadFolderMerge.moveTitles(
            context,
            unmakeable("root", unmakeable("Renamed")),
            source,
            "Renamed",
            listOf("Old"),
        ) shouldBe
            false
    }

    /** A lookup that failed on a folder already there would have the provider make "Renamed (1)" beside it. */
    @Test
    fun `a title move whose target lookup fails reports the titles left and makes no folder`() {
        File(tmp.root, "Renamed").mkdirs()
        val root = FakeSafProvider.picked(context, tmp.root)
        val source = root.findFile("Reikai")!!
        FakeSafProvider.faultedFolder = tmp.root
        FakeSafProvider.childListingFaults += ChildListingFault.Short(0)

        val done = DownloadFolderMerge.moveTitles(context, root, source, "Renamed", listOf("Old"))

        (done to tmp.root.list()!!.sorted()) shouldBe (false to listOf("Reikai", "Renamed"))
    }

    /** A picked folder answers a failed lookup as absent, which would report the title as nothing to move. */
    @Test
    fun `a title move whose source listing fails reports the titles left`() {
        val root = FakeSafProvider.picked(context, tmp.root)
        val source = root.findFile("Reikai")!!
        FakeSafProvider.faultedFolder = from.parentFile
        FakeSafProvider.childListingFaults += ChildListingFault.Short(0)

        val done = DownloadFolderMerge.moveTitles(context, root, source, "Renamed", listOf("Old"))

        (done to File(from, "Ch 1").list()!!.sorted()) shouldBe (false to listOf("001.jpg", "002.jpg"))
    }

    @Test
    fun `a title move whose title lookup in the target fails reports the title left`() {
        File(tmp.root, "Renamed/Other").mkdirs()
        val root = FakeSafProvider.picked(context, tmp.root)
        val source = root.findFile("Reikai")!!
        FakeSafProvider.faultedFolder = File(tmp.root, "Renamed")
        FakeSafProvider.childListingFaults += ChildListingFault.Short(0)

        val done = DownloadFolderMerge.moveTitles(context, root, source, "Renamed", listOf("Old"))

        (done to File(tmp.root, "Renamed").list()!!.sorted()) shouldBe (false to listOf("Other"))
    }

    /** A failed listing of the survivor would read as no chapters of its own, so none count as already there. */
    @Test
    fun `a merge whose survivor listing fails is left to move`() {
        File(into, "Ch 9/001.jpg").apply { parentFile!!.mkdirs() }.writeText("nine")
        FakeSafProvider.faultedFolder = into
        FakeSafProvider.childListingFaults += ChildListingFault.Short(0)

        val carry = DownloadFolderMerge.merge(
            context,
            FakeSafProvider.picked(context, from),
            FakeSafProvider.picked(context, into),
        )

        (carry.finished to File(from, "Ch 1").list()!!.sorted()) shouldBe (false to listOf("001.jpg", "002.jpg"))
    }

    /** An earlier run set its placed chapter aside in the folder; the retry that places the rest finishes the tidy. */
    @Test
    fun `a retry that places the last chapter sets aside the folder an earlier run began emptying`() {
        File(from, ".moved-Ch 0/001.jpg").apply { parentFile!!.mkdirs() }.writeText("zero")
        val parent = FakeSafProvider.picked(context, from.parentFile!!)

        DownloadFolderMerge.merge(context, parent.findFile("Old")!!, parent.findFile("New")!!)

        from.parentFile!!.list()!!.sorted() shouldBe listOf(".moved-Old", "New")
    }
}
