package reikai.novel.translate

import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import reikai.domain.novel.NovelChapterRepository

class QueueChapterSpecsTest {

    // A chapter planned past the hold finds no row here, so it is done; one held waits for a setting to change
    @ParameterizedTest(name = "on {0}, engine charges {1}, asked {2}: held {3}")
    @CsvSource(
        "false, false, true, true",
        "true, true, false, true",
        "true, true, true, false",
        "true, false, false, false",
    )
    fun `a queued chapter is held while translation is off, or while the engine charges for one nobody asked for`(
        on: Boolean,
        charges: Boolean,
        asked: Boolean,
        held: Boolean,
    ) = runTest {
        val specs = QueueChapterSpecs(
            mockk<NovelChapterRepository> { coEvery { getById(any()) } returns null },
            mockk(),
            mockk<ChapterTranslationService> {
                every { isOn } returns on
                every { paid } returns charges
            },
            mockk(),
        )

        val plan = specs.planFor(TranslationTask(1, seriesId = 1, chapterId = 10, sourceOrder = 1, asked = asked))

        (plan == QueuePlan.Wait) shouldBe held
    }
}
