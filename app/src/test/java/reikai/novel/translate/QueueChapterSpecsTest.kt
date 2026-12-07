package reikai.novel.translate

import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

class QueueChapterSpecsTest {

    @Test
    fun `a queued chapter is held rather than dropped while translation is switched off`() = runTest {
        val specs =
            QueueChapterSpecs(
                mockk(),
                mockk(),
                mockk<ChapterTranslationService> {
                    every { isOn } returns false
                },
                mockk(),
            )

        specs.planFor(TranslationTask(id = 1, seriesId = 1, chapterId = 10, sourceOrder = 1)) shouldBe QueuePlan.Wait
    }
}
