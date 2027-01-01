package reikai.data.local

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.hippo.unifile.UniFile
import io.kotest.matchers.should
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.beInstanceOf
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.runTest
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import reikai.domain.chapter.NoLocalVolumes
import reikai.domain.library.StoredType
import reikai.domain.local.GatedLocalFileJournal
import reikai.domain.local.InMemoryLocalFileJournal
import reikai.domain.local.LocalFileJournal
import reikai.domain.local.LocalFileJournalPlan
import reikai.domain.local.LocalSeriesBlockedException
import reikai.domain.local.LocalSeriesLocks
import reikai.storage.FakeSafProvider
import java.io.File
import kotlin.time.Duration.Companion.seconds

/**
 * An import Replace killed between its old book stepping aside and its copy taking the name is finished or put
 * back at the next start, with no file lost, for both content types; one whose folder cannot be reached holds its
 * series until a retry finds it. Organize files' own replay is LocalOrganizer's, pinned in LocalMovesUnderLockTest.
 */
@RunWith(ParameterizedRobolectricTestRunner::class)
class LocalFileJournalReplayTest(private val type: StoredType) {

    @get:Rule
    val tmp = TemporaryFolder()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val locks = LocalSeriesLocks(NoLocalVolumes)
    private val journal = InMemoryLocalFileJournal()
    private lateinit var old: File
    private lateinit var part: File
    private lateinit var aside: File

    @Before
    fun setUp() {
        val book = if (type == StoredType.NOVELS) "Series - Vol 1.epub" else "Vol 1.cbz"
        old = File(tmp.newFolder("local", "Series"), book).apply { writeText("older") }
        part = File(old.parentFile, "$book.part").apply { writeText("newer") }
        aside = File(old.parentFile, "$book.old")
    }

    // Retries run on a clock of their own, which only a test that wants one advances: runTest's would run an
    // unreachable row's retry forever.
    private val retries = TestCoroutineScheduler()

    private fun replay() = LocalFileJournalReplay(
        context,
        journal,
        locks,
        LocalOrganizer(context, journal, mockk(), locks, CoroutineScope(StandardTestDispatcher(retries))),
    )

    private fun uri(file: File) = UniFile.fromFile(file)!!.uri.toString()

    private suspend fun journaled(folder: String = uri(old.parentFile)) = journal.insert(
        type,
        LocalFileJournalPlan.Replace(folder, old.name, aside.name, part.name, uri(part)),
    )

    private fun folder() = old.parentFile.list()!!.sorted() to old.readText()

    @Test
    fun `a replace killed with the old book stepped aside promotes the whole copy`() = runTest {
        val _ = journaled()
        old.renameTo(aside)

        replay().replay()

        (folder() to journal.entries) shouldBe ((listOf(old.name) to "newer") to emptyList<Any>())
    }

    @Test
    fun `a replace killed before the old book stepped aside keeps it and drops the copy`() = runTest {
        val _ = journaled()

        replay().replay()

        (folder() to journal.entries) shouldBe ((listOf(old.name) to "older") to emptyList<Any>())
    }

    @Test
    fun `a replace killed with only the old book left aside puts it back`() = runTest {
        val _ = journaled()
        old.renameTo(aside)
        part.delete()

        replay().replay()

        (folder() to journal.entries) shouldBe ((listOf(old.name) to "older") to emptyList<Any>())
    }

    /** Another writer took the name meanwhile, which the replace leaves for its row: each book lists at a free name. */
    @Test
    fun `a replace whose name another writer took meanwhile loses neither the old book nor the copy`() = runTest {
        val _ = journaled()
        old.renameTo(aside)
        File(old.parentFile, old.name).writeText("theirs")

        replay().replay()

        old.parentFile.listFiles()!!.map { it.name to it.readText() }.sortedBy { it.second } shouldBe listOf(
            old.name.replace(".", " (3).") to "newer",
            old.name.replace(".", " (2).") to "older",
            old.name to "theirs",
        )
    }

    /** The old book is kept first, so a retry finds the copy alone beside the taken name. */
    @Test
    fun `a replace that kept only the old book keeps the copy too on its next try`() = runTest {
        FakeSafProvider.install(context, tmp.root)
        val folder = FakeSafProvider.picked(context, old.parentFile)
        val partUri = folder.findFile(part.name)!!.uri.toString()
        journal.insert(
            type,
            LocalFileJournalPlan.Replace(folder.uri.toString(), old.name, aside.name, part.name, partUri),
        )
        old.renameTo(aside)
        File(old.parentFile, old.name).writeText("theirs")
        var renames = 0
        FakeSafProvider.onCall = { call, _ -> if (call == "renameDocument" && ++renames == 2) error("provider died") }

        replay().replay()
        FakeSafProvider.onCall = null
        replay().replay()

        old.parentFile.listFiles()!!.map { it.readText() }.sorted() shouldBe listOf("newer", "older", "theirs")
    }

    @Test
    fun `a replace whose folder cannot be reached keeps its row for a later start`() = runTest {
        val id = journaled(folder = uri(File(old.parentFile.parentFile, "Gone")))

        replay().replay()

        journal.entries.map { it.id } shouldBe listOf(id)
    }

    /** Each name was looked up on its own, and lookups that failed read as files that are gone. */
    @Test
    fun `a replace whose folder fails to list at start keeps its row and the old book`() = runTest {
        FakeSafProvider.install(context, tmp.root)
        val folder = FakeSafProvider.picked(context, old.parentFile).uri.toString()
        val id = journal.insert(type, LocalFileJournalPlan.Replace(folder, old.name, aside.name, part.name, uri(part)))
        old.renameTo(aside)
        FakeSafProvider.listingFault = { FakeSafProvider.ChildListingFault.Throw }

        replay().replay()
        FakeSafProvider.listingFault = null

        (journal.entries.map { it.id } to aside.readText()) shouldBe (listOf(id) to "older")
    }

    /** An organize whose note cannot be written is half done, and a refresh must not list it. */
    @Test
    fun `an organize that fails at start holds its series for a repair`() = runTest {
        File(tmp.root, "To").mkdirs()
        val plan = LocalFileJournalPlan.Organize(
            entryId = 1L,
            root = uri(tmp.root),
            fromSeries = "From",
            toSeries = "To",
            volumeKeys = emptyMap(),
            urls = emptyList(),
            ownersBefore = emptyList(),
            ownersAfter = emptyList(),
            steps = listOf(LocalFileJournalPlan.FileStep.Rename(listOf("From"), "To")),
        )
        val _ = journal.insert(type, plan)
        val failing = object : LocalFileJournal by journal {
            override suspend fun update(id: Long, plan: LocalFileJournalPlan): Unit = error("the disk is full")
        }
        val organizer =
            LocalOrganizer(context, failing, mockk(), locks, CoroutineScope(StandardTestDispatcher(retries)))

        LocalFileJournalReplay(context, failing, locks, organizer).replay()

        locks.isBlocked(type, listOf("From", "To")) shouldBe true
    }

    /** Left as it is, the old book is in no listing, so the series waits on a repair as an organize's does. */
    @Test
    fun `a replace that cannot be finished at start holds its series for a repair`() = runTest {
        FakeSafProvider.install(context, tmp.root)
        val folder = FakeSafProvider.picked(context, old.parentFile).uri.toString()
        journal.insert(type, LocalFileJournalPlan.Replace(folder, old.name, aside.name, part.name, uri(part)))
        old.renameTo(aside)
        part.delete()
        FakeSafProvider.onCall = { call, _ -> if (call == "renameDocument") error("no") }

        replay().replay()
        FakeSafProvider.onCall = null

        runCatching { locks.withSeries(type, "Series") {} }.exceptionOrNull() should
            beInstanceOf<LocalSeriesBlockedException>()
    }

    /** A replace swapped but not yet cleaned up, in a series folder the provider cannot reach at start. */
    private suspend fun unreachable(series: String?) {
        FakeSafProvider.install(context, tmp.root)
        val folder = FakeSafProvider.picked(context, old.parentFile)
        val partUri = folder.findFile(part.name)!!.uri.toString()
        journal.insert(
            type,
            LocalFileJournalPlan.Replace(folder.uri.toString(), old.name, aside.name, part.name, partUri, series),
        )
        old.renameTo(aside)
        check(old.parentFile.renameTo(File(old.parentFile.parentFile, "Away")))
    }

    private suspend fun isHeld() =
        runCatching { locks.withSeries(type, "Series") {} }.exceptionOrNull() is LocalSeriesBlockedException

    /** A later import of the same name would take the copy for stale and the replay would then drop the old book. */
    @Test
    fun `a replace whose folder cannot be reached at start holds its series`() = runTest {
        unreachable(series = "Series")

        replay().replay()

        isHeld() shouldBe true
    }

    @Test
    fun `a held replace is finished by its retry once the folder is back and the series opens`() = runTest {
        unreachable(series = "Series")
        replay().replay()

        check(File(old.parentFile.parentFile, "Away").renameTo(old.parentFile))
        retries.advanceTimeBy(3.seconds)
        retries.runCurrent()

        Triple(folder(), journal.entries, isHeld()) shouldBe
            Triple(listOf(old.name) to "newer", emptyList<Any>(), false)
    }

    /** The retry read the row just before Forget took the lock, and must not replay what Forget dropped. */
    @Test
    fun `a held replace whose row Forget drops as its retry reads it leaves the folder as it is`() = runTest {
        unreachable(series = "Series")
        val gated = GatedLocalFileJournal(journal)
        val organizer = LocalOrganizer(context, gated, mockk(), locks, CoroutineScope(StandardTestDispatcher(retries)))
        LocalFileJournalReplay(context, gated, locks, organizer).replay()
        check(File(old.parentFile.parentFile, "Away").renameTo(old.parentFile))
        val (read, release) = gated.holdNextRead()
        retries.advanceTimeBy(3.seconds)
        read.await()

        organizer.forget(type, listOf("Series"))
        release.complete(Unit)
        retries.runCurrent()

        old.parentFile.list()!!.sorted() shouldBe listOf(aside.name, part.name).sorted()
    }

    /** The folder's name then comes from the folder's own address. */
    @Test
    fun `a replace written before its series name was kept still holds its series`() = runTest {
        unreachable(series = null)

        replay().replay()

        isHeld() shouldBe true
    }

    companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun types() = listOf(StoredType.MANGA, StoredType.NOVELS)
    }
}
