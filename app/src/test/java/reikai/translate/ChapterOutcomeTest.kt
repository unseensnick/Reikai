package reikai.translate

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.MethodSource
import reikai.translate.ChapterTranslationResult.Reason
import reikai.translate.engine.TranslationResult.ErrorCode

/** How a queued chapter's run ends, the one rule both types' queue subjects answer with. */
class ChapterOutcomeTest {

    @ParameterizedTest(name = "{0}")
    @MethodSource("runs")
    fun `a run ends as its parts and its caller say`(
        @Suppress("UNUSED_PARAMETER") name: String,
        parts: List<PartResult>,
        wanted: Boolean,
        outcome: ChapterOutcome,
    ) {
        chapterOutcome(parts, expected = 2, wanted) shouldBe outcome
    }

    // Retry pays the engine for the same runaway answer, so the network is not named in its place; free, the queue tries again
    @ParameterizedTest(name = "{0} then {1}, cut off paid {2}: {3}")
    @CsvSource(
        "NETWORK_ERROR, CUT_OFF, true, CUT_OFF",
        "SERVICE_UNAVAILABLE, CUT_OFF, true, CUT_OFF",
        "BAD_ANSWER, CUT_OFF, true, CUT_OFF",
        "NETWORK_ERROR, BAD_ANSWER, true, NETWORK_ERROR",
        "CUT_OFF, RATE_LIMITED, true, RATE_LIMITED",
        "CUT_OFF, STORAGE_FAILED, true, STORAGE_FAILED",
        "CUT_OFF, NETWORK_ERROR, false, NETWORK_ERROR",
    )
    fun `a paid answer cut off is named over a fault that may pass`(
        first: ErrorCode,
        second: ErrorCode,
        paid: Boolean,
        named: ErrorCode,
    ) {
        val parts = listOf(first, second).map { PartResult.Failed(it, paidCutOff = paid && it == ErrorCode.CUT_OFF) }

        chapterOutcome(parts, expected = 2, wanted = true) shouldBe ChapterOutcome.Failed(named)
    }

    @Test
    fun `a chapter answered by several engines across its parts names each once, in the order they answered`() {
        val parts = listOf(
            PartResult.Whole(emptyMap(), "Claude"),
            PartResult.Whole(emptyMap(), "Claude + OpenAI"),
            PartResult.Whole(emptyMap(), "OpenAI"),
        )

        (chapterResultOf(parts, expected = 3) as ChapterTranslationResult.Translated).engine shouldBe "Claude + OpenAI"
    }

    companion object {
        private val whole = PartResult.Whole(emptyMap(), "engine")

        private fun partial(reason: Reason, error: ErrorCode? = null) = PartResult.Partial(emptyMap(), reason, error)

        @JvmStatic
        fun runs() = listOf(
            Arguments.of("every part whole is done", listOf(whole, whole), true, ChapterOutcome.Done),
            // Finished before the caller went, so it is not queued to be translated again
            Arguments.of(
                "every part whole is done though no caller wants it",
                listOf(whole, whole),
                false,
                ChapterOutcome.Done,
            ),
            Arguments.of("a part never reached fails with no reason", listOf(whole), true, ChapterOutcome.Failed(null)),
            Arguments.of(
                "settings changed under a part is tried again",
                listOf(whole, partial(Reason.SETTINGS_CHANGED)),
                true,
                ChapterOutcome.SettingsChanged,
            ),
            Arguments.of("a part stopped stops", listOf(whole, partial(Reason.STOPPED)), true, ChapterOutcome.Stopped),
            Arguments.of(
                "a caller no longer wanting it stops a failed run",
                listOf(whole, PartResult.Failed(ErrorCode.NETWORK_ERROR)),
                false,
                ChapterOutcome.Stopped,
            ),
            Arguments.of(
                "a part the engine refused fails with its code",
                listOf(whole, PartResult.Failed(ErrorCode.RATE_LIMITED)),
                true,
                ChapterOutcome.Failed(ErrorCode.RATE_LIMITED),
            ),
            Arguments.of(
                "a part left partly blank fails as that, not as an answer nobody could read",
                listOf(whole, partial(Reason.INCOMPLETE)),
                true,
                ChapterOutcome.Failed(null, partlyBlank = true),
            ),
            Arguments.of(
                "a part left blank beside one the network failed is both, the fault being worth another try",
                listOf(partial(Reason.INCOMPLETE), PartResult.Failed(ErrorCode.NETWORK_ERROR)),
                true,
                ChapterOutcome.Failed(ErrorCode.NETWORK_ERROR, partlyBlank = true),
            ),
            // The queue tries the network's fault once more on its own, whichever page came first
            Arguments.of(
                "a fault that may pass outranks an answer of no use before it",
                listOf(PartResult.Failed(ErrorCode.BAD_ANSWER), PartResult.Failed(ErrorCode.NETWORK_ERROR)),
                true,
                ChapterOutcome.Failed(ErrorCode.NETWORK_ERROR),
            ),
            Arguments.of(
                "a refusal every page would meet outranks a fault that may pass before it",
                listOf(PartResult.Failed(ErrorCode.SERVICE_UNAVAILABLE), PartResult.Failed(ErrorCode.RATE_LIMITED)),
                true,
                ChapterOutcome.Failed(ErrorCode.RATE_LIMITED),
            ),
            Arguments.of(
                "a part nothing could store outranks a refusal before it",
                listOf(PartResult.Failed(ErrorCode.RATE_LIMITED), PartResult.Failed(ErrorCode.STORAGE_FAILED)),
                true,
                ChapterOutcome.Failed(ErrorCode.STORAGE_FAILED),
            ),
            Arguments.of(
                "of two answers of no use the first page's is named",
                listOf(PartResult.Failed(ErrorCode.DECLINED), PartResult.Failed(ErrorCode.BAD_ANSWER)),
                true,
                ChapterOutcome.Failed(ErrorCode.DECLINED),
            ),
            // The queue pauses on it, or the next chapters are each paid for with nowhere to keep them
            Arguments.of(
                "a part nothing could store outranks one that failed before it",
                listOf(PartResult.Failed(ErrorCode.DECLINED), PartResult.Failed(ErrorCode.STORAGE_FAILED)),
                true,
                ChapterOutcome.Failed(ErrorCode.STORAGE_FAILED),
            ),
            Arguments.of(
                "a part nothing could store outranks a network fault beside one left partly blank",
                listOf(
                    partial(Reason.INCOMPLETE, ErrorCode.NETWORK_ERROR),
                    partial(Reason.ENGINE_FAILED, ErrorCode.STORAGE_FAILED),
                ),
                true,
                ChapterOutcome.Failed(ErrorCode.STORAGE_FAILED, partlyBlank = true),
            ),
            Arguments.of(
                "an engine failure with no code fails as unknown",
                listOf(whole, partial(Reason.ENGINE_FAILED)),
                true,
                ChapterOutcome.Failed(ErrorCode.UNKNOWN),
            ),
            Arguments.of(
                "a part an engine nobody agreed to pay refused stops it, so it is planned and held again",
                listOf(whole, partial(Reason.NOT_ASKED)),
                true,
                ChapterOutcome.Stopped,
            ),
            // Parts ending differently, the outranked one first, so the order they ended in cannot answer
            Arguments.of(
                "settings changed outranks a stop",
                listOf(partial(Reason.STOPPED), partial(Reason.SETTINGS_CHANGED)),
                true,
                ChapterOutcome.SettingsChanged,
            ),
            Arguments.of(
                "a stop outranks a part left partly blank",
                listOf(partial(Reason.INCOMPLETE), partial(Reason.STOPPED)),
                true,
                ChapterOutcome.Stopped,
            ),
            Arguments.of(
                "an engine nobody agreed to pay outranks a part left partly blank",
                listOf(partial(Reason.INCOMPLETE), partial(Reason.NOT_ASKED)),
                true,
                ChapterOutcome.Stopped,
            ),
            Arguments.of(
                "a part left partly blank outranks one the engine failed",
                listOf(partial(Reason.ENGINE_FAILED), partial(Reason.INCOMPLETE)),
                true,
                ChapterOutcome.Failed(null, partlyBlank = true),
            ),
        )
    }
}
