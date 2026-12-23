package reikai.data.work

import androidx.work.WorkInfo
import io.kotest.matchers.shouldBe
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource

/** WorkManager runs work the system stopped again from the same input, so only other ends drop its files. */
class WorkRunEndTest {

    @ParameterizedTest(name = "{0}")
    @MethodSource("ends")
    fun `a run is done with its files only when it finished or was cancelled`(
        case: String,
        stopped: Boolean,
        reason: Int,
        over: Boolean,
    ) {
        runIsOver(stopped, reason) shouldBe over
    }

    // Past the daily limit a rerun can hold no service, so the queue pauses; any other stop leaves it to the rerun
    @ParameterizedTest(name = "{0}: {3}")
    @MethodSource("stops")
    fun `only a stop at the daily time limit, or one before Android names its reasons, counts as the limit`(
        case: String,
        stopped: Boolean,
        reason: Int,
        atLimit: Boolean,
    ) {
        stoppedAtTimeLimit(stopped, reason) shouldBe atLimit
    }

    private companion object {
        @JvmStatic
        fun ends() = listOf(
            Arguments.of("finished", false, WorkInfo.STOP_REASON_NOT_STOPPED, true),
            Arguments.of("cancelled from the notice", true, WorkInfo.STOP_REASON_CANCELLED_BY_APP, true),
            Arguments.of("timed out", true, WorkInfo.STOP_REASON_FOREGROUND_SERVICE_TIMEOUT, false),
            Arguments.of("stopped for the device's state", true, WorkInfo.STOP_REASON_DEVICE_STATE, false),
        )

        @JvmStatic
        fun stops() = listOf(
            Arguments.of("the daily limit", true, WorkInfo.STOP_REASON_FOREGROUND_SERVICE_TIMEOUT, true),
            Arguments.of("no reason named", true, WorkInfo.STOP_REASON_UNKNOWN, true),
            Arguments.of("finished", false, WorkInfo.STOP_REASON_NOT_STOPPED, false),
            Arguments.of("one job's own ten minutes", true, WorkInfo.STOP_REASON_TIMEOUT, false),
            Arguments.of("the network went", true, WorkInfo.STOP_REASON_CONSTRAINT_CONNECTIVITY, false),
            Arguments.of("cancelled by the app", true, WorkInfo.STOP_REASON_CANCELLED_BY_APP, false),
        )
    }
}
