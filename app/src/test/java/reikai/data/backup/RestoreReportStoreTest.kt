package reikai.data.backup

import eu.kanade.tachiyomi.data.backup.restoreReportStore
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class RestoreReportStoreTest {

    @TempDir
    lateinit var folder: File

    @Test
    fun `a report saved during a run is read back after the process is gone`() = runTest {
        val run = restoreReportStore(folder)
        run.begin(listOf(RestoreSection.MANGA), now = 1)
        run.fail(RestoreSection.MANGA, "A [Source]: broken", now = 2)
        run.done(RestoreSection.MANGA)

        val afterRestart = restoreReportStore(folder).apply { load() }

        afterRestart.report.value shouldBe run.report.value
    }

    @Test
    fun `a rerun of the restore starts its report afresh`() = runTest {
        val store = restoreReportStore(folder)
        store.begin(listOf(RestoreSection.MANGA), now = 1)
        store.fail(RestoreSection.MANGA, "A [Source]: broken")
        store.chapterConflicts(1)

        store.begin(listOf(RestoreSection.MANGA), now = 5)

        store.report.value!!.failures.shouldBeEmpty()
        store.report.value!!.chapterConflicts shouldBe 0
        restoreReportStore(folder).apply { load() }.report.value!!.startedAt shouldBe 5
    }

    @Test
    fun `chapter conflicts add up across batches without counting as failures`() = runTest {
        val store = restoreReportStore(folder)
        store.begin(listOf(RestoreSection.MANGA, RestoreSection.NOVELS))
        store.chapterConflicts(2)
        store.chapterConflicts(3)
        store.finish(RestoreReport.Status.FINISHED)

        val saved = restoreReportStore(folder).apply { load() }.report.value!!
        saved.chapterConflicts shouldBe 5
        saved.failureCount shouldBe 0
        saved.failures.shouldBeEmpty()
    }

    @Test
    fun `an older report opens without chapter conflicts`() = runTest {
        File(folder, "restore-report.json").writeText("""{"status":"FINISHED","startedAt":1}""")

        val saved = restoreReportStore(folder).apply { load() }.report.value!!

        saved.chapterConflicts shouldBe 0
    }

    // The worker finishes a cancelled run from its finally, inside the cancelled job.
    @Test
    fun `a cancelled run still saves how it ended`() = runTest {
        val store = restoreReportStore(folder)
        store.begin(listOf(RestoreSection.MANGA))
        val run = launch {
            try {
                awaitCancellation()
            } finally {
                store.finish(RestoreReport.Status.CANCELLED)
            }
        }
        runCurrent()

        run.cancelAndJoin()

        restoreReportStore(folder).apply { load() }.report.value!!.status shouldBe RestoreReport.Status.CANCELLED
    }

    @Test
    fun `failures past the listed limit are counted but not kept`() = runTest {
        val store = restoreReportStore(folder)
        store.begin(listOf(RestoreSection.NOVELS))

        repeat(MAX_LISTED_FAILURES + 1) { store.fail(RestoreSection.NOVELS, "entry $it") }

        val report = store.report.value!!
        report.failures shouldHaveSize MAX_LISTED_FAILURES
        report.failureCount shouldBe MAX_LISTED_FAILURES + 1
    }

    // The report is shared as one intent, which a few pages carried in error messages would overflow.
    @Test
    fun `a failure's text is cut to the kept length`() = runTest {
        val store = restoreReportStore(folder)
        store.begin(listOf(RestoreSection.MANGA))

        store.fail(RestoreSection.MANGA, "x".repeat(MAX_FAILURE_LENGTH * 10))

        store.report.value!!.failures.single().message.length shouldBe MAX_FAILURE_LENGTH
    }

    // The report screen shows the run's error in its headline, and it is shared with the rest.
    @Test
    fun `the error that stopped a run is cut to the kept length`() = runTest {
        val store = restoreReportStore(folder)
        store.begin(listOf(RestoreSection.MANGA))

        store.finish(RestoreReport.Status.FAILED, error = "x".repeat(MAX_FAILURE_LENGTH * 10))

        store.report.value!!.error!!.length shouldBe MAX_FAILURE_LENGTH
    }

    @Test
    fun `a cut stops short of a surrogate pair rather than splitting it`() = runTest {
        val store = restoreReportStore(folder)
        store.begin(listOf(RestoreSection.MANGA))

        store.fail(RestoreSection.MANGA, "x".repeat(MAX_FAILURE_LENGTH - 1) + "😀")

        store.report.value!!.failures.single().message shouldBe "x".repeat(MAX_FAILURE_LENGTH - 1)
    }
}
