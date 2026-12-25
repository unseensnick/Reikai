package reikai.presentation.novel.details

import android.net.Uri
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import reikai.domain.library.StoredType
import reikai.novel.export.EpubRun
import reikai.novel.export.EpubTextMode
import reikai.novel.export.NovelEpubExportWorker
import reikai.presentation.reader.NovelReaderViewModelHarness
import reikai.storage.deleteUnwritten
import reikai.translate.Billing
import reikai.translate.Payees
import reikai.util.resetVirtualDispatchers
import reikai.util.virtualDispatchers

/**
 * Export as EPUB names its range by the ids of the chapters its dialog counted, as the range is picked: the page
 * saves those across the system picker, where the process can die and a recount can shift every position.
 */
class NovelExportRestoreTest {

    @BeforeEach
    fun setUp() {
        virtualDispatchers(UnconfinedTestDispatcher())
    }

    @AfterEach
    fun tearDown() {
        unmockkObject(NovelEpubExportWorker)
        resetVirtualDispatchers()
    }

    /** The dialog counted three chapters on the device; returns their ids and what [pick] made of the range. */
    private suspend fun TestScope.picked(pick: NovelDetailsViewModel.() -> EpubRun?): Pair<List<Long>, EpubRun?> =
        NovelReaderViewModelHarness.create(testScheduler).use { harness ->
            val novelId = harness.novel(harness.source("alpha"))
            val chapters = (1..3).map { harness.chapter(novelId, it.toDouble()) }
            chapters.forEach { harness.download(it, "text") }
            val model = harness.openDetails(novelId)
            withTimeout(10_000) {
                model.state.filterIsInstance<NovelDetailsState.Loaded>().first { it.chapters.size == 3 }
            }
            model.showExportDialog()
            withTimeout(10_000) {
                model.state.filterIsInstance<NovelDetailsState.Loaded>()
                    .first { (it.dialog as? NovelDetailsDialog.ExportEpub)?.onDevice == 3 }
            }
            chapters.map { it.id } to model.pick()
        }

    @Test
    fun `a picked range names its chapters by id`() = runTest {
        val (ids, run) = picked { exportRun(from = 2, to = 3) }

        run shouldBe EpubRun(2, ids[1], ids[2])
    }

    // The engines can change with the picker open, or with the process dead behind it. An export asked about already
    // names what it agreed to, one that was free when picked names nothing
    @ParameterizedTest(name = "agreed to {0}, {1} charges, {2}: exports {3}, asks {4}")
    @CsvSource(
        nullValues = ["null"],
        value = [
            "Claude, Claude, TRANSLATED, true, null",
            "Claude, DeepL, TRANSLATED, false, DeepL",
            "null, DeepL, BOTH, false, DeepL",
            "Claude, null, TRANSLATED, true, null",
            "null, null, TRANSLATED, true, null",
            "null, DeepL, ORIGINAL, true, null",
        ],
    )
    fun `an export whose file is picked pays only what was asked about, and asks first for anything else`(
        agreed: String?,
        charging: String?,
        mode: EpubTextMode,
        exports: Boolean,
        asks: String?,
    ) = runTest {
        mockkObject(NovelEpubExportWorker)
        // Whom it may pay, and when its picker opened, by which a file no book was written in is told
        val started = mutableListOf<Pair<String?, Long>>()
        every { NovelEpubExportWorker.start(any(), any(), any(), any(), any(), any(), any(), any(), any()) } answers {
            started += arg<String?>(7) to arg<Long>(8)
        }
        val target = mockk<Uri>()
        val asked = NovelReaderViewModelHarness.create(testScheduler).use { harness ->
            harness.translationActions = mockk {
                every { billing(StoredType.NOVELS) } returns charging?.let { Billing(it, Payees(it)) }
            }
            harness.exportedChapters = mockk {
                coEvery { waitForTranslate(match { it.size == 2 }) } returns true
            }
            val novelId = harness.novel(harness.source("alpha"))
            val chapters = (1..3).map { harness.chapter(novelId, it.toDouble()) }
            chapters.forEach { harness.download(it, "text") }
            val model = harness.openDetails(novelId)

            val run = EpubRun(2, chapters[1].id, chapters[2].id)
            model.exportEpub(target, includePictures = true, run, mode, agreed?.let(::Payees), pickedSince = 7)
            advanceUntilIdle()

            model.exportAsk.value
        }

        started shouldBe if (exports) listOf(agreed to 7L) else emptyList()
        Triple(asked?.billing?.engine, asked?.count, asked?.target) shouldBe
            if (asks == null) Triple(null, null, null) else Triple(asks, 2, target)
    }

    // Before a file is picked for it
    @ParameterizedTest(name = "{0} charges, {1}, a chapter waiting {2}: asks {3}")
    @CsvSource(
        nullValues = ["null"],
        value = [
            "DeepL, TRANSLATED, true, true",
            "DeepL, TRANSLATED, false, false",
            "null, BOTH, true, false",
            "DeepL, ORIGINAL, true, false",
        ],
    )
    fun `an export is asked about before its file is picked only where something is to be paid for`(
        charging: String?,
        mode: EpubTextMode,
        waits: Boolean,
        asks: Boolean,
    ) = runTest {
        val picks = mutableListOf<String>()
        val asked = NovelReaderViewModelHarness.create(testScheduler).use { harness ->
            harness.translationActions = mockk {
                every { billing(StoredType.NOVELS) } returns charging?.let { Billing(it, Payees(it)) }
            }
            harness.exportedChapters = mockk { coEvery { waitForTranslate(any()) } returns waits }
            val model = harness.openDetails(harness.novel(harness.source("alpha")))
            model.askBeforeExport(includePictures = true, null, mode) { picks += "file" }
            advanceUntilIdle()

            model.exportAsk.value
        }

        ((asked != null) to picks.size) shouldBe (asks to if (asks) 0 else 1)
    }

    // Each chapter is read as the book would be, which on a long novel takes a while
    @ParameterizedTest(name = "called off {0}")
    @CsvSource("false", "true")
    fun `an export says it is checking its chapters, once however often it is tapped, and can be called off`(
        calledOff: Boolean,
    ) = runTest {
        val picks = mutableListOf<String>()
        val read = CompletableDeferred<Unit>()
        var checks = 0
        NovelReaderViewModelHarness.create(testScheduler).use { harness ->
            harness.translationActions = mockk {
                every { billing(StoredType.NOVELS) } returns Billing("DeepL", Payees("DeepL"))
            }
            harness.exportedChapters = mockk {
                coEvery { waitForTranslate(any()) } coAnswers {
                    checks++
                    read.await()
                    false
                }
            }
            val model = harness.openDetails(harness.novel(harness.source("alpha")))

            repeat(2) { model.askBeforeExport(includePictures = true, null, EpubTextMode.TRANSLATED) { picks += "f" } }
            runCurrent()
            val saidWhile = model.isCheckingExport.value
            if (calledOff) model.cancelExportCheck()
            runCurrent()
            read.complete(Unit)
            advanceUntilIdle()

            Triple(saidWhile, model.isCheckingExport.value, checks) shouldBe Triple(true, false, 1)
        }
        picks.size shouldBe if (calledOff) 0 else 1
    }

    @Test
    fun `an export called off as it checks for a file already picked takes the file away`() = runTest {
        mockkStatic(::deleteUnwritten)
        mockkObject(NovelEpubExportWorker)
        val removed = mutableListOf<Uri>()
        every { deleteUnwritten(any(), any(), any()) } answers { removed.add(secondArg()) }
        val target = mockk<Uri>()
        try {
            NovelReaderViewModelHarness.create(testScheduler).use { harness ->
                harness.translationActions = mockk {
                    every { billing(StoredType.NOVELS) } returns Billing("DeepL", Payees("DeepL"))
                }
                harness.exportedChapters =
                    mockk { coEvery { waitForTranslate(any()) } coAnswers { awaitCancellation() } }
                val model = harness.openDetails(harness.novel(harness.source("alpha")))
                model.exportEpub(target, includePictures = true, null, EpubTextMode.TRANSLATED, null, pickedSince = 7)
                runCurrent()

                model.cancelExportCheck()
                advanceUntilIdle()

                (model.exportAsk.value to model.isCheckingExport.value) shouldBe (null to false)
            }
        } finally {
            unmockkStatic(::deleteUnwritten)
        }

        removed shouldBe listOf(target)
        verify(exactly = 0) {
            NovelEpubExportWorker.start(any(), any(), any(), any(), any(), any(), any(), any(), any())
        }
    }

    // Asked again with its file picked: a no takes the empty file away, a yes writes it
    @ParameterizedTest(name = "answered yes {0}")
    @CsvSource("true", "false")
    fun `only a no to an export whose file is picked takes the file away`(yes: Boolean) = runTest {
        mockkStatic(::deleteUnwritten)
        val removed = mutableListOf<Pair<Uri, Long>>()
        every { deleteUnwritten(any(), any(), any()) } answers { removed.add(secondArg<Uri>() to thirdArg<Long>()) }
        val target = mockk<Uri>()
        try {
            NovelReaderViewModelHarness.create(testScheduler).use { harness ->
                harness.translationActions = mockk {
                    every { billing(StoredType.NOVELS) } returns Billing("DeepL", Payees("DeepL"))
                }
                harness.exportedChapters = mockk { coEvery { waitForTranslate(any()) } returns true }
                val novelId = harness.novel(harness.source("alpha"))
                val model = harness.openDetails(novelId)
                model.exportEpub(target, includePictures = true, null, EpubTextMode.TRANSLATED, null, pickedSince = 7)
                advanceUntilIdle()

                if (yes) model.confirmExportAsk() else model.dismissExportAsk()
                advanceUntilIdle()

                model.exportAsk.value shouldBe null
            }
        } finally {
            unmockkStatic(::deleteUnwritten)
        }

        removed shouldBe if (yes) emptyList() else listOf(target to 7L)
    }

    /** The page then exports nothing, so such a range is never widened to every chapter on the device. */
    @Test
    fun `a range past what the dialog counted names nothing`() = runTest {
        val (_, run) = picked { exportRun(from = 4, to = 4) }

        run shouldBe null
    }
}
