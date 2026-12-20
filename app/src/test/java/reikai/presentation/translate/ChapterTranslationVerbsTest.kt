package reikai.presentation.translate

import androidx.compose.material3.SnackbarHostState
import io.kotest.matchers.shouldBe
import io.mockk.mockk
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import reikai.translate.Billing
import reikai.translate.Payees

/**
 * Translate on chosen chapters: an engine that charges asks first however few they are and queues them agreed to the
 * engine it named, a free one queues them at once agreed to none.
 */
class ChapterTranslationVerbsTest {

    @ParameterizedTest(name = "billing {0}: asks {1}")
    @CsvSource(nullValues = ["null"], value = ["Claude, true", "null, false"])
    fun `one chapter is asked about first on an engine that charges, and queued at once on a free one`(
        billing: String?,
        asks: Boolean,
    ) = runTest {
        val scope = CoroutineScope(coroutineContext + Job())
        val payees = billing?.let { Payees("$it:account") }
        val queued = mutableListOf<Pair<List<Long>, Payees?>>()
        val verbs = ChapterTranslationVerbs<Long>(
            scope,
            scope,
            SnackbarHostState(),
            mockk(relaxed = true),
            clearSelection = {},
            billing = { billing?.let { Billing(it, Payees("$it:account")) } },
            askAbove = { 0 },
            queue = { chapters, _, agreed ->
                queued += chapters to agreed
                chapters.size
            },
            forget = { true },
        )

        verbs.translate(listOf(7L), again = false)
        advanceUntilIdle()

        val asked = verbs.asking.value != null
        val queuedFirst = queued.isNotEmpty()
        verbs.asking.value?.let(verbs::confirm)
        advanceUntilIdle()

        (asked to queuedFirst) shouldBe (asks to !asks)
        queued shouldBe listOf(listOf(7L) to payees)
        scope.cancel()
    }

    @ParameterizedTest(name = "{0} chapters, ask above {1}: asks {2}")
    @CsvSource("11, 10, true", "10, 10, false", "3, 10, false", "11, 0, false")
    fun `a free engine asks first only above the count the user set`(count: Int, above: Int, asks: Boolean) = runTest {
        val scope = CoroutineScope(coroutineContext + Job())
        var queued = 0
        val verbs = ChapterTranslationVerbs<Long>(
            scope,
            scope,
            SnackbarHostState(),
            mockk(relaxed = true),
            clearSelection = {},
            billing = { null },
            askAbove = { above },
            queue = { chapters, _, _ -> chapters.size.also { queued += it } },
            forget = { true },
        )

        verbs.translate(List(count) { it.toLong() }, again = false)
        advanceUntilIdle()

        ((verbs.asking.value != null) to queued) shouldBe (asks to if (asks) 0 else count)
        scope.cancel()
    }

    @ParameterizedTest(name = "the delete {0}: failure shown {1}")
    @CsvSource("succeeds, false", "fails, true", "throws, true")
    fun `a delete that fails or throws says it failed`(outcome: String, shown: Boolean) = runTest {
        val scope = CoroutineScope(coroutineContext + Job())
        // An app scope like the real one, whose failure is logged rather than failing the test
        val appScope = CoroutineScope(
            SupervisorJob() + StandardTestDispatcher(testScheduler) + CoroutineExceptionHandler { _, _ -> },
        )
        val snackbar = SnackbarHostState()
        val verbs = ChapterTranslationVerbs<Long>(
            scope,
            appScope,
            snackbar,
            mockk(relaxed = true),
            clearSelection = {},
            billing = { null },
            askAbove = { 0 },
            queue = { _, _, _ -> 0 },
            forget = {
                when (outcome) {
                    "throws" -> error("disk")
                    else -> outcome == "succeeds"
                }
            },
        )

        verbs.delete(listOf(7L))
        verbs.asking.value?.let(verbs::confirm)
        advanceUntilIdle()

        (snackbar.currentSnackbarData != null) shouldBe shown
        scope.cancel()
    }
}
