package reikai.presentation.backup

import io.kotest.matchers.shouldBe
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import reikai.data.backup.RestoreReport

class RestoreReportShownTest {

    // status NONE means no report has been saved yet.
    @ParameterizedTest(name = "{0}, pending {1}: {2}")
    @CsvSource(
        "NONE, false, NONE",
        "NONE, true, WAITING",
        "FINISHED, true, WAITING",
        "RUNNING, true, RUNNING",
        "RUNNING, false, INTERRUPTED",
        "FINISHED, false, FINISHED",
        "CANCELLED, false, CANCELLED",
        "FAILED, false, FAILED",
    )
    fun `a saved report reads by whether a restore is still queued`(
        status: String,
        pending: Boolean,
        expected: RestoreReportShown,
    ) {
        val report = status.takeUnless { it == "NONE" }
            ?.let { RestoreReport(status = RestoreReport.Status.valueOf(it), startedAt = 0) }

        restoreReportShown(report, pending) shouldBe expected
    }
}
