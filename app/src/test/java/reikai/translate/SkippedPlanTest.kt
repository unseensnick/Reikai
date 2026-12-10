package reikai.translate

import io.kotest.matchers.shouldBe
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import reikai.translate.engine.TranslationResult.ErrorCode

/** What the queue does with a chapter planned to show as its original, the same rule for both content types. */
class SkippedPlanTest {

    @ParameterizedTest(name = "{0}: {1}")
    @MethodSource("plans")
    fun `a chapter waits on a model on its way, fails on one that could not be fetched, and else ends`(
        reason: TranslationStatus.Reason,
        plan: QueuePlan,
    ) {
        skippedPlan(TranslationStatus.Original(reason)) shouldBe plan
    }

    companion object {
        @JvmStatic
        fun plans() = listOf(
            Arguments.of(TranslationStatus.Reason.DOWNLOADING, QueuePlan.Held(HoldReason.MODELS)),
            Arguments.of(
                TranslationStatus.Reason.LANGUAGE_MODEL_FAILED,
                QueuePlan.Failed(ErrorCode.MODEL_DOWNLOAD_FAILED),
            ),
            Arguments.of(TranslationStatus.Reason.UNSUPPORTED_LANGUAGE, QueuePlan.Done),
        )
    }
}
