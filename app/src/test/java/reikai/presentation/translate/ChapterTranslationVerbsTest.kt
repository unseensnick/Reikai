package reikai.presentation.translate

import androidx.compose.material3.SnackbarHostState
import io.kotest.matchers.shouldBe
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import reikai.novel.translate.Billing

/** Translate on chosen chapters: an engine that charges asks first however few they are, a free one queues them. */
class ChapterTranslationVerbsTest {

    @ParameterizedTest(name = "billing {0}: asks {1}")
    @CsvSource(nullValues = ["null"], value = ["Claude, true", "null, false"])
    fun `one chapter is asked about first on an engine that charges, and queued at once on a free one`(
        billing: String?,
        asks: Boolean,
    ) = runTest {
        val scope = CoroutineScope(coroutineContext + Job())
        val queued = mutableListOf<List<Long>>()
        val verbs = ChapterTranslationVerbs<Long>(
            scope,
            scope,
            SnackbarHostState(),
            mockk(relaxed = true),
            clearSelection = {},
            billing = { billing?.let(::Billing) },
            queue = { chapters, _ ->
                queued += chapters
                chapters.size
            },
            forget = { true },
        )

        verbs.translate(listOf(7L), again = false)
        advanceUntilIdle()

        (verbs.asking.value != null) shouldBe asks
        queued.isEmpty() shouldBe asks
        scope.cancel()
    }
}
