package eu.kanade.tachiyomi.extension.installer

import io.kotest.matchers.shouldBe
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource

class StaleSessionReportTest {

    @ParameterizedTest(name = "reported {0}, active {1}: stale {2}")
    @CsvSource(
        "7, 7, false",
        "6, 7, true",
        "6, , true",
        "-1, 7, false",
        "-1, , false",
    )
    fun `only a report naming another session than the active one is ignored`(
        reported: Int,
        active: Int?,
        stale: Boolean,
    ) {
        isStaleSessionReport(reported, active) shouldBe stale
    }
}
