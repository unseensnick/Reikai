package reikai.translate

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import eu.kanade.tachiyomi.util.lang.Hash
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import reikai.domain.entry.EntryId
import reikai.domain.library.StoredType
import reikai.domain.local.MovedChapter
import reikai.domain.translate.MemoryTranslationCache
import reikai.domain.translate.NoPendingCarries
import reikai.storage.FakeSafProvider
import reikai.storage.FakeSafProvider.ChildListingFault
import reikai.translate.page.Seams
import tachiyomi.domain.storage.service.StorageManager

/** The storage folder over a picked SAF folder, whose provider can answer a listing it has not finished loading. */
@RunWith(RobolectricTestRunner::class)
class TranslationFolderSafTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val chapter = TranslatedChapter(EntryId.Manga(1), 10, "2", "T", "C", "/c")

    private fun folder(authority: String = FakeSafProvider.EXTERNAL_STORAGE): TranslationFolder {
        val root = FakeSafProvider.picked(context, tmp.root.resolve("translations").apply { mkdirs() }, authority)
        val storage = mockk<StorageManager> { every { getTranslationsDirectory() } returns root }
        return TranslationFolder(context, storage)
    }

    @Test
    fun `a write after a listing that was still loading keeps the units already in the file`() = runTest {
        FakeSafProvider.install(context, tmp.root)
        folder().write(chapter, "en", mapOf("a" to "A"))
        // The folder holding the chapter's file answers its first listing (files, then their count) as still loading
        var loading = 2
        FakeSafProvider.listingFault = { parent ->
            ChildListingFault.Loading.takeIf {
                loading > 0 && parent.listFiles().orEmpty().any { it.name.endsWith(".json") }
            }?.also { loading-- }
        }

        folder().write(chapter, "en", mapOf("b" to "B"))

        folder().read(chapter, "en")?.get("a") shouldBe "A"
    }

    // Read as empty, the names kept there would be paid for again
    @Test
    fun `names of a folder still loading are unreadable, and a file it does not list is not replaced`() = runTest {
        FakeSafProvider.install(context, tmp.root)
        val other = chapter.copy(chapterId = 11, chapterUrl = "/d")
        fun name(asked: String, at: Long) = listOf(NameAnswer(asked, asked, "k", at, apart = true))
        folder().writeNames(mapOf(chapter to name("a", 1)), "en") shouldBe true
        val name = tmp.root.walk().first { it.name.startsWith("names.en.") }.name
        fun fault(fault: ChildListingFault) {
            FakeSafProvider.listingFault = { parent ->
                fault.takeIf { parent.listFiles().orEmpty().any { it.name == name } }
            }
        }

        fault(ChildListingFault.Loading)
        val loading = folder().readNames(listOf(chapter), "en", afresh = false)
        fault(ChildListingFault.Without(name))
        val written = folder().writeNames(mapOf(other to name("b", 2)), "en")
        FakeSafProvider.listingFault = null

        (loading to written) shouldBe (null to true)
        folder().readNames(listOf(chapter, other), "en", afresh = false)?.byAsked?.keys shouldBe setOf("a", "b")
    }

    @Test
    fun `a page's texts the provider cut short are offered again only once nothing can bring them back`() = runTest {
        FakeSafProvider.install(context, tmp.root)
        val own = chapter.series.let { TranslatedSeries(it, "2", "T").ownTexts }
        FakeSafProvider.onCall = { call, target ->
            if (call == "renameDocument" && target.name.startsWith("names.en.")) {
                target.resolveSibling(target.name + "_tmp").let { it.writeText(it.readText().take(40)) }
            }
        }
        val title = NameAnswer("title", "Title".repeat(20), "k", 1, apart = true)
        folder().writeNames(mapOf(own to listOf(title)), "en")
        FakeSafProvider.onCall = null
        suspend fun isWhole() = folder().readNames(listOf(own), "en", afresh = true)?.isWhole

        val now = isWhole()
        namesFiles().single().setLastModified(System.currentTimeMillis() - 25 * 60 * 60 * 1000) shouldBe true

        (now to isWhole()) shouldBe (false to true)
        namesFiles().single().readText().length shouldBe 40
    }

    @Test
    fun `a page's texts follow a rename whose chapters are deleted before its carry`() = runTest {
        FakeSafProvider.install(context, tmp.root)
        val old = TranslatedSeries.local(StoredType.MANGA, 1, "old")
        val new = TranslatedSeries.local(StoredType.MANGA, 1, "new")
        fun name(of: String) = listOf(NameAnswer(of, "N$of", "k", 1, apart = true))
        folder().writeNames(mapOf(old.ownTexts to name("own"), old.chapter(10, "c", "old/c") to name("c")), "en")
        val waiting = TranslationStorageTest.Waiting(MovedChapter(1, "old", "old/c", 1, "new", "new/c"))
        fun storage() = TranslationStorage(MemoryTranslationCache(), folder(), waiting)
        suspend fun delete() = storage().forget(listOf(new.chapter(10, "c", "new/c"))) {}

        FakeSafProvider.onCall = { call, target ->
            // Only the series' own folder is renamed to a name without an extension
            if (call == "renameDocument" && target.extension.isEmpty()) error("killed")
        }
        val killed = runCatching { delete() }.getOrDefault(false)
        FakeSafProvider.onCall = null

        (killed to delete()) shouldBe (false to true)
        folder().readNames(listOf(new.ownTexts), "en", afresh = true)?.byAsked?.keys shouldBe setOf("own")
    }

    // A provider can end a stream early without failing (LocalFiles.writeNew)
    @Test
    fun `gathering loses no name where the provider cut the gathered file short`() = runTest {
        FakeSafProvider.install(context, tmp.root)
        val folder = folder()
        fun one(n: Int) = chapter.copy(chapterId = n.toLong(), chapterUrl = "/$n")
        var renames = 0
        FakeSafProvider.onCall = { call, target ->
            if (call == "renameDocument" && target.name.startsWith("names.en.") && ++renames == 21) {
                target.resolveSibling(target.name + "_tmp").let { it.writeText(it.readText().take(200)) }
            }
        }
        repeat(20) { n ->
            folder.writeNames(mapOf(one(n) to listOf(NameAnswer("a$n", "N$n", "k$n", 1, apart = true))), "en") shouldBe
                true
        }
        FakeSafProvider.onCall = null

        renames shouldBe 21
        folder().readNames(List(20, ::one), "en", afresh = false)?.byAsked?.size shouldBe 20
    }

    @Test
    fun `a series' old epochs whose folder is still loading read as unreadable`() = runTest {
        FakeSafProvider.install(context, tmp.root)
        val kept = SeriesEpochs("series", mapOf("/c" to "chapter"))
        folder().write(chapter, "en", mapOf("a" to "A"))
        writeOldEpochs(tmp.root.resolve("translations"), chapter.owner, kept)
        var loading = 2
        FakeSafProvider.listingFault = { parent ->
            ChildListingFault.Loading.takeIf {
                loading > 0 && parent.listFiles().orEmpty().any { it.name == "series.json" }
            }?.also { loading-- }
        }

        val seen = folder().readEpochs(chapter.owner)

        (seen to folder().readEpochs(chapter.owner)) shouldBe (null to kept)
    }

    @Test
    fun `a chapter whose finished record the folder refused is not reported finished`() = runTest {
        FakeSafProvider.install(context, tmp.root)
        FakeSafProvider.onCall = { call, target ->
            if (call in WRITES && target.name.startsWith("finished.")) error("write refused")
        }

        val recorded = folder().finish(chapter, "en", "Name")

        recorded shouldBe false
    }

    // The series' own folder, found by its parent's listing, since its address is a hash of the series'
    private fun seriesFolder() = tmp.root.resolve("translations/manga/2").listFiles()!!.single()

    @Test
    fun `a series whose folder cannot be found or listed reads no units or pages and keeps its epochs`() = runTest {
        FakeSafProvider.install(context, tmp.root)
        val kept = SeriesEpochs("series")
        folder().write(chapter, "en", mapOf("a" to "A"))
        writeOldEpochs(tmp.root.resolve("translations"), chapter.owner, kept)
        FakeSafProvider.failingDocuments += seriesFolder()
        val source = seriesFolder().parentFile
        FakeSafProvider.listingFault = { parent -> ChildListingFault.Loading.takeIf { parent == source } }
        val folder = folder()

        val read = folder.read(chapter, "en") to folder.readPage(chapter, "en", 0, "k")
        val seen = folder.readEpochs(chapter.owner)
        FakeSafProvider.failingDocuments.clear()
        FakeSafProvider.listingFault = null

        (read to (seen to folder().readEpochs(chapter.owner))) shouldBe ((null to KeptPage.Unknown) to (null to kept))
    }

    // Another provider's lookup lists the folder, so one listing that came back short misses the series
    @Test
    fun `a series folder a lookup missed is found by a listing proven whole`() = runTest {
        FakeSafProvider.install(context, tmp.root, FakeSafProvider.OTHER)
        val folder = folder(FakeSafProvider.OTHER)
        folder.write(chapter, "en", mapOf("a" to "A"))
        FakeSafProvider.faultedFolder = seriesFolder().parentFile
        FakeSafProvider.childListingFaults += ChildListingFault.Short(0)

        folder(FakeSafProvider.OTHER).read(chapter, "en") shouldBe mapOf("a" to "A")
    }

    @Test
    fun `a chapter with no series folder yet lists its parent once for all its pages`() = runTest {
        FakeSafProvider.install(context, tmp.root)
        folder().write(TranslatedChapter(EntryId.Manga(2), 11, "2", "U", "C", "/other"), "en", mapOf("a" to "A"))
        val folder = folder()
        var listings = 0
        FakeSafProvider.listingFault = {
            listings++
            null
        }

        val kept = (0 until 20).map { folder.readPage(chapter, "en", it, "k") }

        (kept.distinct() to listings) shouldBe (listOf(KeptPage.None) to 2)
    }

    @Test
    fun `a chapter with no pages kept yet lists its series folder once for all its pages`() = runTest {
        FakeSafProvider.install(context, tmp.root)
        val folder = folder()
        folder.write(chapter, "en", mapOf("a" to "A"))
        var listings = 0
        FakeSafProvider.listingFault = {
            listings++
            null
        }

        val kept = (0 until 20).map { folder.readPage(chapter, "en", it, "k") }

        (kept.distinct() to listings) shouldBe (listOf(KeptPage.None) to 0)
    }

    @Test
    fun `a chapter with one page kept lists nothing more for the pages it has not`() = runTest {
        FakeSafProvider.install(context, tmp.root)
        val folder = folder()
        val _ = folder.writePage(chapter, "en", 0, "k", byteArrayOf(1)) { true }
        var listings = 0
        FakeSafProvider.listingFault = {
            listings++
            null
        }

        val kept = (1..20).map { folder.readPage(chapter, "en", it, "k") }

        (kept.distinct() to listings) shouldBe (listOf(KeptPage.None) to 0)
    }

    @Test
    fun `a page whose chapter was deleted reads as not kept`() = runTest {
        FakeSafProvider.install(context, tmp.root)
        val folder = folder()
        val _ = folder.writePage(chapter, "en", 0, "k", byteArrayOf(1)) { true }

        folder.delete(listOf(chapter))

        folder.readPage(chapter, "en", 0, "k") shouldBe KeptPage.None
    }

    @Test
    fun `a page drawn again under a new key reads its old key as not kept`() = runTest {
        FakeSafProvider.install(context, tmp.root)
        val folder = folder()
        val _ = folder.writePage(chapter, "en", 0, "k", byteArrayOf(1)) { true }
        val _ = folder.writePage(chapter, "en", 0, "k2", byteArrayOf(2)) { true }

        folder.readPage(chapter, "en", 0, "k") shouldBe KeptPage.None
    }

    @Test
    fun `a strip seam drawn again under a new key keeps its old key, which a kept page may hold`() = runTest {
        FakeSafProvider.install(context, tmp.root)
        val folder = folder()
        val _ = folder.writePage(chapter, "en", Seams.index(0), "k", byteArrayOf(1)) { true }
        val _ = folder.writeRecord(chapter, "en", Seams.index(0), "r", byteArrayOf(1)) { true }
        val _ = folder.writePage(chapter, "en", Seams.index(0), "k2", byteArrayOf(2)) { true }
        val _ = folder.writeRecord(chapter, "en", Seams.index(0), "r2", byteArrayOf(2)) { true }

        folder.readPage(chapter, "en", Seams.index(0), "k").keptBytes()!!.toList() shouldBe listOf<Byte>(1)
        folder.readRecord(chapter, "en", Seams.index(0), "r").keptBytes()!!.toList() shouldBe
            listOf<Byte>(1)
    }

    @Test
    fun `a chapter whose units were deleted reads none rather than unreadable`() = runTest {
        FakeSafProvider.install(context, tmp.root)
        val folder = folder()
        folder.write(chapter, "en", mapOf("a" to "A"))

        folder.delete(listOf(chapter))

        folder.read(chapter, "en") shouldBe emptyMap()
    }

    // A root the storage manager cannot hand over may still hold every file, read back once it can
    @Test
    fun `Clear translations is not reported done while the storage folder cannot be handed over`() = runTest {
        val storage = mockk<StorageManager> { every { getTranslationsDirectory() } returns null }

        TranslationFolder(context, storage).clearAll() shouldBe false
    }

    // A finished mark that stays shows the chapter translated in the details list though its files are gone
    @Test
    fun `Delete translation is not reported done while the chapter's finished mark stays`() = runTest {
        FakeSafProvider.install(context, tmp.root)
        folder().write(chapter, "en", mapOf("a" to "A"))
        folder().finish(chapter, "en", "Name")
        FakeSafProvider.onCall = { call, target ->
            if (call in WRITES && target.name.startsWith("finished.")) error("write refused")
        }

        folder().delete(listOf(chapter)) shouldBe false
    }

    // Read as none, a record that cannot be read would clear the details list's marks with nothing to read it again
    @Test
    fun `a finished record that cannot be read answers that it cannot tell`() = runTest {
        FakeSafProvider.install(context, tmp.root)
        folder().finish(chapter, "en", "Name")
        FakeSafProvider.onCall = { call, target ->
            if (call == "openDocument" && target.name.startsWith("finished.")) error("read refused")
        }

        folder().finished(listOf(chapter), "en") shouldBe null
    }

    // A carry answering true is forgotten, so a file it left behind would be paid for again under the new address
    @Test
    fun `a move whose file could not be copied answers false and carries it on the next try`() = runTest {
        FakeSafProvider.install(context, tmp.root)
        val moved = TranslatedChapter(EntryId.Manga(2), 10, "2", "U", "C", "/c")
        folder().write(chapter, "en", mapOf("a" to "A"))
        FakeSafProvider.onCall = { call, target ->
            if (call == "createDocument" && target.name.startsWith(hashOf("/c"))) error("copy refused")
        }

        val first = folder().move(listOf(chapter to moved))
        FakeSafProvider.onCall = null
        val second = folder().move(listOf(chapter to moved))

        (first to second) shouldBe (false to true)
        folder().read(moved, "en") shouldBe mapOf("a" to "A")
    }

    // A run that wrote at the new address before a replay leaves the name taken: the old file's answers and pages it
    // lacks still move over, its own winning, rather than stay behind for good once the carry is forgotten
    @Test
    fun `a move onto a name a run already wrote merges what that one lacks`() = runTest {
        FakeSafProvider.install(context, tmp.root)
        val moved = TranslatedChapter(EntryId.Manga(2), 10, "2", "U", "C", "/c")
        folder().write(chapter, "en", mapOf("a" to "Old", "b" to "B"))
        val _ = folder().writePage(chapter, "en", 0, "k0", byteArrayOf(1)) { true }
        val _ = folder().writePage(chapter, "en", 1, "k1", byteArrayOf(2)) { true }
        folder().write(moved, "en", mapOf("a" to "New"))
        val _ = folder().writePage(moved, "en", 1, "k1", byteArrayOf(3)) { true }

        val carried = folder().move(listOf(chapter to moved))

        carried shouldBe true
        folder().read(moved, "en") shouldBe mapOf("a" to "New", "b" to "B")
        listOf(0 to "k0", 1 to "k1").map { (index, key) ->
            folder().readPage(moved, "en", index, key).keptBytes()?.toList()
        } shouldBe listOf(listOf<Byte>(1), listOf<Byte>(3))
        folder().read(chapter, "en") shouldBe emptyMap()
    }

    // A pages folder a kill cut off mid-copy is no folder a page kept at the new address may adopt, or the replay
    // would find its cut-off pages there and take them for carried; Delete translation takes such a leftover too
    @Test
    fun `a pages folder cut off mid-copy is never adopted by a page kept at the new address`() = runTest {
        FakeSafProvider.install(context, tmp.root)
        val moved = TranslatedChapter(EntryId.Manga(2), 10, "2", "U", "C", "/c")
        val _ = folder().writePage(chapter, "en", 0, "k0", byteArrayOf(1)) { true }
        FakeSafProvider.onCall = { call, target ->
            if (call == "openDocument" && target.path.contains(hashOf("U"))) error("write cut off")
            if (call == "deleteDocument" && target.path.contains(hashOf("U"))) error("cleanup cut off")
        }
        val _ = folder().move(listOf(chapter to moved))
        FakeSafProvider.onCall = null

        val _ = folder().writePage(moved, "en", 1, "k1", byteArrayOf(3)) { true }
        val carried = folder().move(listOf(chapter to moved))

        carried shouldBe true
        folder().readPage(moved, "en", 0, "k0").keptBytes()?.toList() shouldBe listOf<Byte>(1)
        folder().delete(listOf(moved)) shouldBe true
        tmp.root.resolve("translations").walk().filter { it.name.startsWith(hashOf("/c")) }.toList() shouldBe
            emptyList()
    }

    // A kill mid-copy is a copy cut off that its own cleanup never removed: it must not pass for carried on the replay,
    // for a units file and a pages folder alike
    @Test
    fun `a copy cut off mid-move is carried whole on the next try`() = runTest {
        FakeSafProvider.install(context, tmp.root)
        val moved = TranslatedChapter(EntryId.Manga(2), 10, "2", "U", "C", "/c")
        folder().write(chapter, "en", mapOf("a" to "A"))
        val _ = folder().writePage(chapter, "en", 0, "k", byteArrayOf(1, 2)) { true }
        FakeSafProvider.onCall = { call, target ->
            if (call == "openDocument" && target.path.contains(hashOf("T"))) error("read cut off")
            if (call == "deleteDocument" && target.path.contains(hashOf("U"))) error("cleanup cut off")
        }

        val first = folder().move(listOf(chapter to moved))
        FakeSafProvider.onCall = null
        val second = folder().move(listOf(chapter to moved))

        (first to second) shouldBe (false to true)
        folder().read(moved, "en") shouldBe mapOf("a" to "A")
        folder().readPage(moved, "en", 0, "k").keptBytes()?.toList() shouldBe listOf<Byte>(1, 2)
    }

    // A series renamed whole moves its folder by one rename, then each chapter whose own address changed: cut off between,
    // the replay finds the folder under its new name and goes on there
    @Test
    fun `a series rename cut off after its folder moved renames its chapters on the next try`() = runTest {
        FakeSafProvider.install(context, tmp.root)
        val moved = TranslatedChapter(EntryId.Manga(1), 10, "2", "U", "C", "/d")
        folder().write(chapter, "en", mapOf("a" to "A"))
        FakeSafProvider.onCall = { call, target ->
            if (call == "renameDocument" && target.name.startsWith(hashOf("/d"))) error("rename cut off")
        }

        val first = folder().move(listOf(chapter to moved))
        FakeSafProvider.onCall = null
        val second = folder().move(listOf(chapter to moved))

        (first to second) shouldBe (false to true)
        folder().read(moved, "en") shouldBe mapOf("a" to "A")
    }

    // Relinked onto the address of a series deleted since, whose folder stayed, an untranslated series has nothing to
    // carry: only a rename that really began, its folder already moved, goes on in the folder it finds there
    @Test
    fun `a rename whose folder never moved goes on in no folder it finds at the new address`() = runTest {
        FakeSafProvider.install(context, tmp.root)
        val moved = TranslatedChapter(EntryId.Manga(1), 10, "2", "U", "C", "/d")
        val leftover = TranslatedChapter(EntryId.Manga(9), 11, "2", "U", "Other", "/e")
        folder().write(leftover, "en", mapOf("e" to "E"))

        val carried = folder().move(listOf(chapter to moved))

        carried shouldBe true
        folder().readEpochs(moved.owner)?.keyedAs.orEmpty() shouldBe emptyMap()
    }

    // An earlier build cut off between the folder's rename and its chapters' wrote no record of the rename: the folder
    // still holding the chapters under their old names is this rename's, so it goes on
    @Test
    fun `a rename an earlier build began goes on where the folder holds its chapters under their old names`() =
        runTest {
            FakeSafProvider.install(context, tmp.root)
            val moved = TranslatedChapter(EntryId.Manga(1), 10, "2", "U", "C", "/d")
            folder().write(chapter.copy(seriesUrl = "U"), "en", mapOf("a" to "A"))

            val carried = folder().move(listOf(chapter to moved))

            carried shouldBe true
            folder().read(moved, "en") shouldBe mapOf("a" to "A")
        }

    @Test
    fun `a move whose target folder cannot be listed answers false`() = runTest {
        FakeSafProvider.install(context, tmp.root)
        val moved = TranslatedChapter(EntryId.Manga(1), 10, "2", "U", "C", "/c")
        folder().write(chapter, "en", mapOf("a" to "A"))
        folder().write(TranslatedChapter(EntryId.Manga(1), 11, "2", "U", "D", "/d"), "en", mapOf("b" to "B"))
        val target = tmp.root.resolve("translations/manga/2").listFiles()!!.single {
            it.listFiles().orEmpty().any { file -> file.name.startsWith(hashOf("/d")) }
        }
        FakeSafProvider.listingFault = { parent -> ChildListingFault.Loading.takeIf { parent == target } }

        val carried = folder().move(listOf(chapter to moved))

        carried shouldBe false
    }

    private companion object {
        val WRITES = setOf("createDocument", "renameDocument")

        fun hashOf(address: String) = Hash.sha256(address).take(16)
    }

    @Test
    fun `deleting many of a series' chapters lists its folder no more often than deleting one`() = runTest {
        FakeSafProvider.install(context, tmp.root)
        val folder = folder()
        val storage = TranslationStorage(MemoryTranslationCache(), folder, NoPendingCarries)
        val one = listOf(TranslatedChapter(EntryId.Manga(1), 10, "2", "A", "C", "/a/1"))
        val three = (1..3).map { TranslatedChapter(EntryId.Manga(1), 20L + it, "2", "B", "C$it", "/b/$it") }
        (one + three).forEach {
            folder.write(it, "en", mapOf("u" to "U"))
            folder.finish(it, "en", null)
        }
        var listings = 0
        FakeSafProvider.listingFault = {
            listings++
            null
        }

        val _ = storage.forget(one) {}
        val forOne = listings
        val _ = storage.forget(three) {}

        listings - forOne shouldBe forOne
    }

    private fun unitsFile() = seriesFolder().listFiles()!!.single { ".en.json" in it.name }

    private fun setAside() = unitsFile().let { file ->
        check(file.renameTo(seriesFolder().resolve(file.name + ".old")))
        file.name + ".old"
    }

    // A listing is two queries, the files and then their count
    private fun hideFromOneListing(name: String) {
        var queries = 0
        val dir = seriesFolder()
        FakeSafProvider.listingFault = { parent ->
            ChildListingFault.Without(name).takeIf { parent == dir && queries++ < 2 }
        }
    }

    // What a write killed between its two renames leaves: the earlier file set aside, its name held by nothing
    @Test
    fun `a set aside file one listing missed is merged with, not lost`() = runTest {
        FakeSafProvider.install(context, tmp.root)
        folder().write(chapter, "en", mapOf("a" to "A"))
        hideFromOneListing(setAside())

        folder().write(chapter, "en", mapOf("b" to "B")) shouldBe true

        folder().read(chapter, "en")!!.keys shouldBe setOf("a", "b")
    }

    @Test
    fun `a set aside file whose rename back was refused once is merged with, not lost`() = runTest {
        FakeSafProvider.install(context, tmp.root)
        folder().write(chapter, "en", mapOf("a" to "A"))
        val _ = setAside()
        var refused = 0
        FakeSafProvider.onCall = { call, _ -> if (call == "renameDocument" && refused++ == 0) error("refused") }

        folder().write(chapter, "en", mapOf("b" to "B")) shouldBe true

        folder().read(chapter, "en")!!.keys shouldBe setOf("a", "b")
    }

    @Test
    fun `a units file whose name changed case is read and written again`() = runTest {
        FakeSafProvider.install(context, tmp.root)
        FakeSafProvider.caseBlind = true
        folder().write(chapter, "en", mapOf("a" to "A"))
        check(unitsFile().let { it.renameTo(it.resolveSibling(it.name.uppercase())) })

        folder().write(chapter, "en", mapOf("b" to "B")) shouldBe true

        folder().read(chapter, "en")!!.keys shouldBe setOf("a", "b")
    }

    private fun one(n: Int) = chapter.copy(chapterId = n.toLong(), chapterUrl = "/$n")
    private fun answer(n: Int) = listOf(NameAnswer("a$n", "N$n", "k$n", 1, apart = true))
    private fun namesFiles() = tmp.root.walk().filter { it.isFile && it.name.startsWith("names.en.") }.toList()

    @Test
    fun `a delete that reads a file short once loses none of its names`() = runTest {
        FakeSafProvider.install(context, tmp.root)
        folder().writeNames(mapOf(one(1) to answer(1), one(2) to answer(2)), "en") shouldBe true
        val whole = namesFiles().single().readText()
        FakeSafProvider.onCall = { call, target ->
            if (call == "openDocument" && target.name.startsWith("names.en.")) target.writeText(whole.take(30))
        }
        folder().delete(listOf(one(3))) shouldBe false
        FakeSafProvider.onCall = null
        namesFiles().forEach { it.writeText(whole) }
        folder().readNames(listOf(one(1), one(2)), "en", afresh = true)!!.byAsked.size shouldBe 2
    }

    @Test
    fun `gathering deletes no file a fresh listing left out`() = runTest {
        FakeSafProvider.install(context, tmp.root)
        val folder = folder()
        repeat(19) { n -> folder.writeNames(mapOf(one(n) to answer(n)), "en") shouldBe true }
        val files = namesFiles().sortedBy { it.name }
        val dir = files.first().parentFile!!
        val hidden = files.last()
        val lost = (0..18).single { "\"a$it\"" in hidden.readText() }
        // Deleted by another device, which has the folder listed again mid way
        check(files.first().delete())
        FakeSafProvider.listingFault = { parent -> ChildListingFault.Without(hidden.name).takeIf { parent == dir } }
        folder.writeNames(mapOf(one(19) to answer(19)), "en") shouldBe true
        FakeSafProvider.listingFault = null
        val kept = folder().readNames(List(20, ::one), "en", afresh = true)!!.byAsked.keys
        ("a$lost" in kept) shouldBe true
    }
}
