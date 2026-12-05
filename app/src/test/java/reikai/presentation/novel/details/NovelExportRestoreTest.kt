package reikai.presentation.novel.details

import io.kotest.matchers.shouldBe
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import reikai.novel.export.EpubRun
import reikai.presentation.reader.NovelReaderViewModelHarness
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
    fun tearDown() = resetVirtualDispatchers()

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
            model.showExportDialog(hasEngine = false)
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

    /** The page then exports nothing, so such a range is never widened to every chapter on the device. */
    @Test
    fun `a range past what the dialog counted names nothing`() = runTest {
        val (_, run) = picked { exportRun(from = 4, to = 4) }

        run shouldBe null
    }
}
