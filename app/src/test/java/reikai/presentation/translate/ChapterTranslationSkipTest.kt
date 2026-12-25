package reikai.presentation.translate

import android.content.Context
import androidx.compose.material3.SnackbarHostState
import androidx.test.core.app.ApplicationProvider
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import reikai.translate.Billing
import reikai.translate.Deletion
import reikai.translate.Payees

/** A details page's Translate on picked chapters, some not downloaded: what its snackbar says. */
@RunWith(ParameterizedRobolectricTestRunner::class)
class ChapterTranslationSkipTest(
    private val picked: Int,
    private val left: Int,
    private val paid: Boolean,
    private val shown: String,
) {

    @Test
    fun `the snackbar counts the chapters left out as not downloaded`() = runTest {
        val scope = CoroutineScope(coroutineContext + Job())
        val snackbar = SnackbarHostState()
        val verbs = ChapterTranslationVerbs<Long>(
            scope,
            scope,
            snackbar,
            ApplicationProvider.getApplicationContext<Context>(),
            clearSelection = {},
            billing = { _, _ -> Billing("Claude", Payees("Claude:account")).takeIf { paid } },
            askAbove = { 0 },
            queue = { chapters, _, _ -> chapters.size },
            forget = { Deletion.WHOLE },
        )

        verbs.translate(List(picked) { it.toLong() }, again = false, left = left)
        advanceUntilIdle()
        verbs.asking.value?.let(verbs::confirm)
        advanceUntilIdle()

        snackbar.currentSnackbarData?.visuals?.message shouldBe shown
        scope.cancel()
    }

    companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0} picked, {1} left out, paid {2}")
        fun cases() = listOf(
            arrayOf<Any>(2, 0, false, "2 chapters queued for translation"),
            arrayOf<Any>(2, 1, false, "2 chapters queued for translation. 1 chapter not downloaded, so not queued"),
            arrayOf<Any>(2, 1, true, "2 chapters queued for translation. 1 chapter not downloaded, so not queued"),
            arrayOf<Any>(0, 3, false, "3 chapters not downloaded, so not queued"),
            arrayOf<Any>(0, 0, false, "No chapters to translate"),
        )
    }
}
