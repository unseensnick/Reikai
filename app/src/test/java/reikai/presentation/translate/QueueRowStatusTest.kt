package reikai.presentation.translate

import io.kotest.matchers.shouldBe
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import reikai.translate.HoldReason
import reikai.translate.QueueEntry
import reikai.translate.QueueState
import reikai.translate.engine.TranslationResult

/** Where a queue row says its chapter stands, from the entry and whether it is running now. */
class QueueRowStatusTest {

    enum class Case(val state: QueueState, val runningNow: Boolean, val status: QueueRowStatus) {
        QUEUED(QueueState.Queued, false, QueueRowStatus.Waiting),
        RUNNING(QueueState.Running(1), true, QueueRowStatus.Translating),
        HELD_OFF(QueueState.Held(HoldReason.OFF), false, QueueRowStatus.Held(HoldReason.OFF)),
        HELD_CHARGES(QueueState.Held(HoldReason.CHARGES), false, QueueRowStatus.Held(HoldReason.CHARGES)),
        HELD_MODELS(QueueState.Held(HoldReason.MODELS), false, QueueRowStatus.Held(HoldReason.MODELS)),
        HELD_SETUP(QueueState.Held(HoldReason.SETUP), false, QueueRowStatus.Held(HoldReason.SETUP)),
        FAILED(FAILURE, false, QueueRowStatus.Failed(FAILURE)),
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Case::class)
    fun `a row's status follows its entry, translating while it runs`(case: Case) {
        val entry = QueueEntry(id = 1, seriesId = 1, chapterId = 10, sourceOrder = 1, state = case.state)
        val now = setOf(entry.key).takeIf { case.runningNow }.orEmpty()

        queueRowStatus(entry, now) shouldBe case.status
    }

    private companion object {
        val FAILURE = QueueState.Failed.of(TranslationResult.ErrorCode.NETWORK_ERROR)
    }
}
