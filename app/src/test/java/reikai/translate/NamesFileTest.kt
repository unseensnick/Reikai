package reikai.translate

import android.media.MediaScannerConnection
import com.hippo.unifile.UniFile
import io.kotest.matchers.shouldBe
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import reikai.util.stubUniFileStatics
import reikai.util.unstubUniFileStatics
import tachiyomi.domain.storage.service.StorageManager
import java.io.File

/** Names a chapter list bought, on a real disk: what a kill, a second writer or an unreadable file does to them. */
class NamesFileTest {

    @TempDir
    lateinit var root: File

    @BeforeEach
    fun stubStatics() {
        stubUniFileStatics()
        mockkStatic(MediaScannerConnection::class)
        every { MediaScannerConnection.scanFile(any(), any(), any(), any()) } just Runs
    }

    @AfterEach
    fun restoreStatics() {
        unstubUniFileStatics()
        unmockkStatic(MediaScannerConnection::class)
    }

    private fun folder() = TranslationFolder(
        mockk(),
        mockk<StorageManager> {
            every { getTranslationsDirectory() } returns UniFile.fromFile(root)
            every { changes } returns MutableSharedFlow()
        },
    )

    private fun files() = root.walk().filter { it.isFile && it.name.startsWith("names.en.") }.toList()

    private fun fileOf(id: Long) = files().first { "\"a$id\"" in it.readText() }

    private var at = 0L

    private suspend fun TranslationFolder.name(vararg ids: Long) =
        writeNames(ids.associate { chapter(it) to listOf(nameOf(it)) }, "en")

    private fun nameOf(id: Long) = NameAnswer("a$id", "N$id", "k$id", ++at, apart = true)

    /** What was asked that is kept, and those of [ids] it was bought for. */
    private suspend fun kept(vararg ids: Long) =
        folder().readNames(ids.map(::chapter), "en", afresh = false)!!.let { it.byAsked.keys to it.own.keys }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = ["_tmp", ".old"])
    fun `what a kill leaves beside a file being changed loses no name and brings none back`(suffix: String) = runTest {
        folder().name(1, 2) shouldBe true
        val file = fileOf(1)
        val before = file.readText()
        folder().delete(listOf(chapter(1))) shouldBe true
        File(file.path + suffix).writeText(before)

        kept(1, 2) shouldBe (setOf("a2") to setOf(2L))
        folder().delete(listOf(chapter(2))) shouldBe true
        kept(1, 2) shouldBe (emptySet<String>() to emptySet())
    }

    @Test
    fun `a kill between the two renames of a change is recovered whole`() = runTest {
        folder().name(1) shouldBe true
        fileOf(1).let { check(it.renameTo(File(it.path + ".old"))) }

        kept(1) shouldBe (setOf("a1") to setOf(1L))
    }

    @Test
    fun `the list and chapters writing at once each keep their own`() = runTest {
        val folder = folder()
        val ids = (1L..60L)

        ids.map { id ->
            launch {
                folder.name(id) shouldBe true
                folder.write(chapter(id), "en", mapOf("text$id" to "T")) shouldBe true
                folder.finish(chapter(id), "en", "N$id") shouldBe true
            }
        }.joinAll()

        kept(*ids.toList().toLongArray()) shouldBe (ids.map { "a$it" }.toSet() to ids.toSet())
        folder().finished(ids.map(::chapter), "en")?.size shouldBe 60
    }

    // Cut short, or a later build's own form
    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = ["{\"names\":[{\"as", "{\"names\":7}"])
    fun `a file that is no names file is left as it is and costs only its own names`(text: String) = runTest {
        folder().name(1) shouldBe true
        folder().name(2) shouldBe true
        folder().write(chapter(1), "en", mapOf("text" to "T")) shouldBe true
        val broken = fileOf(1).apply { writeText(text) }

        folder().name(3) shouldBe true

        broken.readText() shouldBe text
        kept(1, 2, 3) shouldBe (setOf("a2", "a3") to setOf(2L, 3L))
        folder().read(chapter(1), "en") shouldBe mapOf("text" to "T")
    }

    @Test
    fun `one that cannot be opened hides no chapter's translation, and says a name may be missing`() = runTest {
        folder().name(1) shouldBe true
        folder().name(2) shouldBe true
        folder().write(chapter(2), "en", mapOf("text" to "Paid")) shouldBe true
        fileOf(1).let { it.delete() && it.mkdirs() } shouldBe true

        folder().read(chapter(2), "en") shouldBe mapOf("text" to "Paid")
        folder().readNames(listOf(chapter(1), chapter(2)), "en", afresh = false)?.isWhole shouldBe false
        kept(1, 2) shouldBe (setOf("a2") to setOf(2L))
        folder().delete(listOf(chapter(2))) shouldBe false
        kept(1, 2) shouldBe (emptySet<String>() to emptySet())
    }

    @Test
    fun `names another device synced in while the app runs outlive the next write and a delete`() = runTest {
        val folder = folder()
        folder.name(1) shouldBe true
        folder().name(3, 4) shouldBe true
        folder.name(2) shouldBe true
        folder.delete(listOf(chapter(1))) shouldBe true

        kept(1, 2, 3, 4) shouldBe (setOf("a2", "a3", "a4") to setOf(2L, 3L, 4L))
    }

    @Test
    fun `names alone leave a series as one with nothing kept for a restore`() = runTest {
        folder().name(1) shouldBe true
        folder().keepsSeries(chapter(1).owner) shouldBe KeptSeries.NOTHING

        folder().write(chapter(1), "en", mapOf("text" to "T")) shouldBe true
        folder().keepsSeries(chapter(1).owner) shouldBe KeptSeries.NO_EPOCHS
    }

    // One damaged file would otherwise keep every move of the series' chapters waiting for good
    @ParameterizedTest(name = "into another series {0}")
    @ValueSource(booleans = [false, true])
    fun `a corrupt names file does not hold a move back`(across: Boolean) = runTest {
        folder().name(1) shouldBe true
        folder().name(2) shouldBe true
        fileOf(1).writeText("{")
        val series = if (across) TranslatedSeries.manga(2, 6, "/t") else TranslatedSeries.manga(1, 5, "/s")
        val landed = series.chapter(3, "C3", "/c/3")

        folder().move(listOf(chapter(2) to landed)) shouldBe true

        folder().readNames(listOf(landed), "en", afresh = false)?.own?.keys shouldBe setOf(3L)
    }

    // A place one chapter leaves as another takes it: found by what it was asked, each has its own there
    @Test
    fun `a carry of shifted chapters replayed after a kill keeps each its own name`() = runTest {
        folder().name(1, 2) shouldBe true
        val moves = listOf(chapter(1) to chapter(2), chapter(2) to chapter(3))

        repeat(2) { folder().move(moves) shouldBe true }

        kept(1, 2, 3) shouldBe (setOf("a1", "a2") to setOf(2L, 3L))
    }

    // Its language is the user's to change; the names of the other stay
    @Test
    fun `a chapter carried into a series that has names keeps its own there, and leaves the rest`() = runTest {
        val there = TranslatedSeries.manga(2, 6, "/t")
        folder().name(1, 2) shouldBe true
        folder().writeNames(mapOf(there.chapter(9, "C9", "/c/9") to listOf(nameOf(9))), "en") shouldBe true
        val landed = there.chapter(1, "C1", "/c/1")

        repeat(2) { folder().move(listOf(chapter(1) to landed)) shouldBe true }

        folder().readNames(listOf(landed, there.chapter(9, "C9", "/c/9")), "en", afresh = false)?.own?.keys shouldBe
            setOf(1L, 9L)
        kept(1, 2) shouldBe (setOf("a2") to setOf(2L))
        folder().readNames(listOf(chapter(2)), "de", afresh = false) shouldBe KeptNames()
    }

    // Fix names on disk can land a series' folder in one it had before
    @Test
    fun `a series renamed into a folder already there takes its own texts along, and a chapter's move leaves them`() =
        runTest {
            val series = TranslatedSeries.manga(1, 5, "/s")
            val renamed = TranslatedSeries.manga(1, 5, "/renamed")
            folder().writeNames(mapOf(series.ownTexts to listOf(nameOf(7))), "en") shouldBe true
            folder().name(1) shouldBe true
            val there = renamed.chapter(9, "C9", "/c/9")
            folder().writeNames(mapOf(there to listOf(nameOf(9))), "en") shouldBe true

            folder().move(listOf(chapter(1) to chapter(2))) shouldBe true
            val left = folder().readNames(listOf(series.ownTexts), "en", afresh = false)?.own?.values?.flatMap {
                it.keys
            }
            folder().move(listOf(chapter(2) to renamed.chapter(2, "C2", "/c/2"))) shouldBe true

            left shouldBe listOf("a7")
            folder().readNames(listOf(renamed.ownTexts), "en", afresh = false)?.own?.values?.flatMap {
                it.keys
            } shouldBe
                listOf("a7")
        }

    @Test
    fun `a chapter carried into another series leaves its old series' own texts there`() = runTest {
        val series = TranslatedSeries.manga(1, 5, "/s")
        val other = TranslatedSeries.manga(2, 6, "/t")
        folder().writeNames(mapOf(series.ownTexts to listOf(nameOf(7))), "en") shouldBe true
        folder().name(1) shouldBe true

        folder().move(listOf(chapter(1) to other.chapter(1, "C1", "/c/1"))) shouldBe true

        folder().readNames(listOf(series.ownTexts), "en", afresh = false)?.own?.values?.flatMap { it.keys } shouldBe
            listOf("a7")
        folder().readNames(listOf(other.ownTexts), "en", afresh = false)?.own shouldBe emptyMap()
    }

    // The build before kept no engine with an answer
    @Test
    fun `an answer keeps who gave it, and one kept without that still reads`() = runTest {
        folder().writeNames(mapOf(chapter(1) to listOf(nameOf(1).copy(engine = "Example AI"))), "en") shouldBe true
        suspend fun engine() = folder().readNames(listOf(chapter(1)), "en", afresh = false)!!.byAsked["a1"]?.single()
        val kept = engine()?.engine
        fileOf(1).run { writeText(readText().replace(",\"engine\":\"Example AI\"", "")) }

        kept shouldBe "Example AI"
        engine() shouldBe nameOf(1).copy(at = at - 1)
    }

    @Test
    fun `a delete tells a list that shows only names`() = runTest {
        val folder = folder()
        folder.name(1) shouldBe true
        val told = async(start = CoroutineStart.UNDISPATCHED) { folder.finishedChanges.first() }

        folder.delete(listOf(chapter(1))) shouldBe true

        told.await() shouldBe Unit
    }

    @Test
    fun `a delete takes the names another device synced for that chapter`() = runTest {
        val folder = folder()
        folder.name(1) shouldBe true
        folder().name(2) shouldBe true

        val said = folder.delete(listOf(chapter(2)))

        (said to kept(1, 2)) shouldBe (true to (setOf("a1") to setOf(1L)))
    }

    @Test
    fun `an echo beside the text does not hide the name bought apart`() {
        val name = chapter(1).nameLine
        val kept = KeptNames() + listOf(
            NameAnswer("a", "Paid", "k1", 1, apart = true),
            NameAnswer("a", name, "k2", 2, apart = false),
        )
        kept.held(chapter(1), "a", apart = true)?.answer shouldBe "Paid"
    }

    // Chapter 1's own answers and another's, each as at, beside the text (b) or apart (a), and = for one unchanged
    @ParameterizedTest(name = "own {0}, other {1}, again {2}, apart {3}: {4}")
    @CsvSource(
        // Its own newest, but where another's came since
        "1a, 2a, 0, true, 2a",
        "2a, 1a, 0, true, 2a",
        // An unchanged one of another's hides none that translates
        "1b, 2b=, 0, false, 1b",
        "1a, 2b=, 0, true, 1a",
        "'', 1b 2b=, 0, false, 1b",
        // Its own unchanged one ends what came before it, and is mended by any that came since
        "1a 2b=, 1a, 0, false, 2b=",
        "1a 2b=, 1a, 0, true, ''",
        "1b=, 2a, 0, false, 2a",
        // None at all but unchanged ones
        "'', 1b=, 0, false, 1b=",
        "'', 1a=, 0, true, 1a=",
        // Translate again
        "1a, 1a, 2, true, ''",
        "1a, 3a, 2, true, 3a",
        "1a, 1a 3b=, 2, false, 3b=",
    )
    fun `the answer to a name is chosen by whose it is, when it came and whether it translates`(
        own: String,
        others: String,
        again: Long,
        apart: Boolean,
        chosen: String,
    ) {
        fun entries(of: String) = of.split(" ").filter { it.isNotEmpty() }.map {
            val answer = if (it.endsWith("=")) chapter(1).nameLine else "N$it"
            NameAnswer("a", answer, it, it.take(1).toLong(), apart = it[1] == 'a')
        }
        val kept = KeptNames(
            own = mapOf(1L to KeptNames.newest(entries(own).map { it.asked to it.at })),
            since = mapOf(1L to again),
        ) + entries(own) + entries(others)

        kept.held(chapter(1), "a", apart)?.key.orEmpty() shouldBe chosen
    }

    @Test
    fun `a delete finds the files another device gathered`() = runTest {
        val folder = folder()
        (1L..19L).forEach { folder.name(it) shouldBe true }
        folder().name(20) shouldBe true
        files().size shouldBe 1

        folder.delete(listOf(chapter(1))) shouldBe true
        kept(1).second shouldBe emptySet()
    }

    private companion object {
        fun chapter(id: Long) = TranslatedSeries.manga(1, 5, "/s").chapter(id, "C$id", "/c/$id")
    }
}
