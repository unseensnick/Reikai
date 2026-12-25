package reikai.presentation.translate

import android.content.Context
import androidx.compose.material3.SnackbarHostState
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import reikai.domain.library.StoredType
import reikai.domain.merge.MergeScope
import reikai.translate.Billing
import reikai.translate.Deletion
import reikai.translate.Payees
import reikai.translate.PickedChapter
import reikai.translate.TranslationActions
import reikai.util.mockIoDispatcher
import tachiyomi.core.common.i18n.pluralStringResource
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.i18n.MR

/**
 * Translate on chosen chapters: an engine that charges asks first however few they are and queues them agreed to the
 * engine it named, a free one queues them at once agreed to none.
 */
class ChapterTranslationVerbsTest {

    private val claude = Billing("Claude", Payees("Claude"))

    // Translate again rides along on both paths, as only it makes the queue pass over what is already kept
    @ParameterizedTest(name = "billing {0}, again {1}: asks {2}")
    @CsvSource(
        nullValues = ["null"],
        value = ["Claude, true, true", "Claude, false, true", "null, true, false", "null, false, false"],
    )
    fun `one chapter is asked about first on an engine that charges, and queued at once on a free one`(
        billing: String?,
        again: Boolean,
        asks: Boolean,
    ) = runTest {
        val scope = CoroutineScope(coroutineContext + Job())
        val payees = billing?.let { Payees("$it:account") }
        var charging = billing
        val queued = mutableListOf<Triple<List<Long>, Boolean, Payees?>>()
        val verbs = ChapterTranslationVerbs<Long>(
            scope,
            scope,
            SnackbarHostState(),
            mockk(relaxed = true),
            clearSelection = {},
            billing = { _, _ -> charging?.let { Billing(it, Payees("$it:account")) } },
            askAbove = { 0 },
            queue = { chapters, anew, agreed ->
                queued += Triple(chapters, anew, agreed)
                chapters.size
            },
            forget = { Deletion.WHOLE },
        )

        verbs.translate(listOf(7L), again)
        advanceUntilIdle()

        val asked = verbs.asking.value != null
        val queuedFirst = queued.isNotEmpty()
        // Changed while the ask is up, which the yes does not cover
        charging = "DeepL"
        verbs.asking.value?.let(verbs::confirm)
        advanceUntilIdle()

        (asked to queuedFirst) shouldBe (asks to !asks)
        queued shouldBe listOf(Triple(listOf(7L), again, payees))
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
            billing = { _, _ -> null },
            askAbove = { above },
            queue = { chapters, _, _ -> chapters.size.also { queued += it } },
            forget = { Deletion.WHOLE },
        )

        verbs.translate(List(count) { it.toLong() }, again = false)
        advanceUntilIdle()

        ((verbs.asking.value != null) to queued) shouldBe (asks to if (asks) 0 else count)
        scope.cancel()
    }

    // Finished chapters cost nothing to translate, and all of them cost again when asked anew
    @ParameterizedTest(name = "again {0}")
    @ValueSource(booleans = [true, false])
    fun `chapters translated whole are asked about only to be translated again`(again: Boolean) = runTest {
        mockIoDispatcher(StandardTestDispatcher(testScheduler))
        val scope = CoroutineScope(coroutineContext + Job())
        val actions = mockk<TranslationActions> {
            every { billing(StoredType.NOVELS) } returns claude
            coEvery { billing(StoredType.NOVELS, any(), any()) } returns null
            every { askAbove } returns 0
            coEvery { translate(any(), any(), any(), any(), any()) } returns 1
        }
        val verbs = ChapterTranslationVerbs.of<Long>(
            actions,
            StoredType.NOVELS,
            scope,
            scope,
            SnackbarHostState(),
            mockk(relaxed = true),
            clearSelection = {},
            members = { emptyList() },
            picked = { PickedChapter(it, 1, 0, "Chapter", "/c") },
            mergeScope = { MergeScope.Source },
        )

        verbs.translate(listOf(7L), again)
        advanceUntilIdle()

        (verbs.asking.value != null) shouldBe again
        scope.cancel()
        unmockkStatic(Dispatchers::class)
    }

    @ParameterizedTest(name = "the delete {0}: failure shown {1}")
    @CsvSource("WHOLE, false", "PARTLY, true", "NOT_SAVED, true", "throws, true")
    fun `a delete asks before deleting anything, and says so when it fails or throws`(
        outcome: String,
        shown: Boolean,
    ) = runTest {
        val scope = CoroutineScope(coroutineContext + Job())
        // An app scope like the real one, whose failure is logged rather than failing the test
        val appScope = CoroutineScope(
            SupervisorJob() + StandardTestDispatcher(testScheduler) + CoroutineExceptionHandler { _, _ -> },
        )
        val snackbar = SnackbarHostState()
        val deleted = mutableListOf<Long>()
        val verbs = ChapterTranslationVerbs<Long>(
            scope,
            appScope,
            snackbar,
            mockk(relaxed = true),
            clearSelection = {},
            billing = { _, _ -> claude },
            askAbove = { 0 },
            queue = { _, _, _ -> 0 },
            forget = {
                deleted += it
                if (outcome == "throws") error("disk") else Deletion.valueOf(outcome)
            },
        )

        verbs.delete(listOf(7L))
        advanceUntilIdle()
        deleted shouldBe emptyList()
        verbs.asking.value shouldBe ChapterTranslationVerbs.Ask.Delete(listOf(7L), claude)

        verbs.confirm(checkNotNull(verbs.asking.value))
        advanceUntilIdle()

        deleted shouldBe listOf(7L)
        (snackbar.currentSnackbarData != null) shouldBe shown
        scope.cancel()
    }

    @ParameterizedTest(name = "deleting {0}")
    @ValueSource(booleans = [false, true])
    fun `leaving the page while a verb runs does not cut it short`(deleting: Boolean) = runTest {
        val page = CoroutineScope(coroutineContext + Job())
        val finished = mutableListOf<Long>()
        val slowly = suspend {
            delay(1_000)
            finished += 7L
        }
        val verbs = ChapterTranslationVerbs<Long>(
            page,
            this,
            SnackbarHostState(),
            mockk(relaxed = true),
            clearSelection = {},
            billing = { _, _ -> null },
            askAbove = { 0 },
            queue = { _, _, _ -> 1.also { slowly() } },
            forget = { Deletion.WHOLE.also { slowly() } },
        )

        if (deleting) {
            verbs.confirm(ChapterTranslationVerbs.Ask.Delete(listOf(7L), null))
        } else {
            verbs.translate(listOf(7L), again = false)
        }
        runCurrent()
        page.cancel()
        advanceUntilIdle()

        finished shouldBe listOf(7L)
    }

    // The app scope crashes a debug build on a throw it is handed, and none queued is no chapter queued already
    @ParameterizedTest(name = "{0}: {1}")
    @CsvSource("one is added, queued", "none is added, already queued", "queuing throws, failed")
    fun `queuing says it failed rather than that the chapters were queued already`(case: String, says: String) =
        runTest {
            mockkStatic("tachiyomi.core.common.i18n.LocalizeKt")
            every { any<Context>().stringResource(MR.strings.translation_start_failed) } returns "failed"
            every { any<Context>().stringResource(MR.strings.translation_already_queued) } returns "already queued"
            every { any<Context>().pluralStringResource(MR.plurals.translation_queued, 1, 1) } returns "queued"
            val scope = CoroutineScope(coroutineContext + Job())
            val uncaught = mutableListOf<Throwable>()
            val appScope = CoroutineScope(
                SupervisorJob() + StandardTestDispatcher(testScheduler) +
                    CoroutineExceptionHandler { _, e -> uncaught += e },
            )
            val snackbar = SnackbarHostState()
            val verbs = ChapterTranslationVerbs<Long>(
                scope,
                appScope,
                snackbar,
                mockk(relaxed = true),
                clearSelection = {},
                billing = { _, _ -> null },
                askAbove = { 0 },
                queue = { _, _, _ ->
                    when (case) {
                        "one is added" -> 1
                        "none is added" -> 0
                        else -> error("database or disk is full")
                    }
                },
                forget = { Deletion.WHOLE },
            )

            verbs.translate(listOf(7L), again = true)
            advanceUntilIdle()

            snackbar.currentSnackbarData?.visuals?.message shouldBe says
            uncaught shouldBe emptyList()
            scope.cancel()
            unmockkStatic("tachiyomi.core.common.i18n.LocalizeKt")
        }
}
