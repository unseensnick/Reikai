package reikai.presentation.translate

import androidx.lifecycle.viewModelScope
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import reikai.domain.entry.EntryId
import reikai.translate.Billing
import reikai.translate.HoldReason
import reikai.translate.Payees
import reikai.translate.QueueEntry
import reikai.translate.QueueState
import reikai.translate.TranslationActions
import reikai.translate.TranslationQueue
import reikai.util.resetVirtualDispatchers
import reikai.util.restubDefaultDispatcher
import reikai.util.virtualDispatchers

/**
 * A chapter held for a charge nobody agreed to is queued from the queue screen only as a Translate tap is: asked
 * first while an engine charges, with what was agreed to, and at once while nothing does.
 */
class TranslationQueueAgreeTest {

    private val held =
        QueueEntry(1, seriesId = 1, chapterId = 11, sourceOrder = 3, state = QueueState.Held(HoldReason.CHARGES))
    private val enqueued = mutableListOf<Pair<Boolean, Payees?>>()
    private var model: TranslationQueueScreenModel? = null

    enum class Case(
        val charges: Boolean,
        val answer: (TranslationQueueScreenModel) -> Unit,
        val queued: Payees?,
        val queues: Boolean,
    ) {
        FREE(false, {}, null, true),
        PAID_AGREED(true, { it.confirmAgree() }, PAYEES, true),
        PAID_DISMISSED(true, { it.dismissAgree() }, null, false),
    }

    @AfterEach
    fun tearDown() {
        model?.viewModelScope?.cancel()
        resetVirtualDispatchers()
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Case::class)
    fun `a held chapter's Translate asks first while an engine charges, then queues it as a tap`(case: Case) {
        virtualDispatchers()
        runTest {
            val model = model(this, case.charges)

            model.agree(held.key)
            advanceUntilIdle()
            val asked = model.asking.value != null
            case.answer(model)
            advanceUntilIdle()

            (asked to enqueued) shouldBe (case.charges to listOfNotNull((true to case.queued).takeIf { case.queues }))
        }
    }

    private fun model(scope: TestScope, charges: Boolean): TranslationQueueScreenModel {
        val queue = mockk<TranslationQueue>(relaxed = true) {
            every { queued } returns MutableStateFlow(listOf(held))
            every { running } returns MutableStateFlow(emptySet())
            every { failed } returns MutableStateFlow(emptyList())
            every { paused } returns MutableStateFlow(false)
            every { stoppedRunaway } returns MutableStateFlow(false)
            coEvery { enqueue(EntryId.Novel(1), listOf(11L to 3L), any(), any()) } answers {
                enqueued += (thirdArg<Boolean>() to arg<Payees?>(3))
                1
            }
        }
        val actions = mockk<TranslationActions> {
            // Another engine by the time the ask is answered, which the yes does not cover
            every { billing(held.type) } returnsMany
                listOf(Billing("Paid", PAYEES).takeIf { charges }, Billing("Other", Payees("other:1")))
        }
        restubDefaultDispatcher()
        return TranslationQueueScreenModel(
            queue,
            emptyList(),
            actions,
            mockk(relaxed = true) { every { state } returns MutableStateFlow(reikai.translate.ModelsState.READY) },
            scope,
        ).also { model = it }
    }

    private companion object {
        val PAYEES = Payees("paid:1234")
    }
}
