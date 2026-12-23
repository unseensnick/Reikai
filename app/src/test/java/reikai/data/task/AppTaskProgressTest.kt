package reikai.data.task

import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource

class AppTaskProgressTest {

    private fun banner(
        vararg running: Pair<AppTask, TaskCount>,
        updating: Boolean = true,
        restoring: Boolean = true,
        extensions: Boolean = true,
        translating: Boolean = true,
    ) = bannerTask(running.toMap(), BannerShown(updating, restoring, extensions, translating))

    @Test
    fun `the manga and novel updates show as one percent`() {
        banner(AppTask.MANGA_UPDATE to TaskCount(1, 4), AppTask.NOVEL_UPDATE to TaskCount(3, 4)) shouldBe
            BannerTask.Updating(0.5f)
    }

    @Test
    fun `an update shows before a restore`() {
        banner(AppTask.RESTORE to TaskCount(1, 2), AppTask.NOVEL_UPDATE to TaskCount(1, 4)) shouldBe
            BannerTask.Updating(0.25f)
    }

    @ParameterizedTest(name = "shown {0}: {1}")
    @CsvSource("true, 0.25", "false, ")
    fun `the background translation shows last, behind its own setting`(shown: Boolean, progress: Float?) {
        val task = banner(AppTask.TRANSLATION to TaskCount(1, 4), translating = shown)

        task shouldBe progress?.let { BannerTask.Translating(it) }
    }

    @Test
    fun `a restore shows its own percent`() {
        banner(AppTask.RESTORE to TaskCount(1, 2)) shouldBe BannerTask.Restoring(0.5f)
    }

    @Test
    fun `a job that has not counted its work shows no percent`() {
        banner(AppTask.MANGA_UPDATE to TaskCount(0, 0)) shouldBe BannerTask.Updating(null)
    }

    @Test
    fun `a hidden update gives way to a restore`() {
        banner(AppTask.MANGA_UPDATE to TaskCount(1, 4), AppTask.RESTORE to TaskCount(1, 2), updating = false) shouldBe
            BannerTask.Restoring(0.5f)
    }

    @Test
    fun `an extension update shows on its own and stays out of the library update's percent`() {
        banner(AppTask.EXTENSION_UPDATE to TaskCount(1, 4)) shouldBe BannerTask.UpdatingExtensions(0.25f)
        banner(AppTask.MANGA_UPDATE to TaskCount(1, 2), AppTask.EXTENSION_UPDATE to TaskCount(0, 8)) shouldBe
            BannerTask.Updating(0.5f)
    }

    @Test
    fun `a hidden extension update shows nothing`() {
        banner(AppTask.EXTENSION_UPDATE to TaskCount(1, 4), extensions = false) shouldBe null
    }

    @Test
    fun `a hidden restore shows nothing`() {
        banner(AppTask.RESTORE to TaskCount(1, 2), restoring = false) shouldBe null
    }

    @Test
    fun `a report after the job ends is ignored`() = runTest {
        val progress = AppTaskProgress()
        progress.during(AppTask.RESTORE) {}

        progress.report(AppTask.RESTORE, 5, 10)

        progress.running.value shouldBe emptyMap()
    }

    @Test
    fun `a report during the job is kept`() = runTest {
        val progress = AppTaskProgress()

        progress.during(AppTask.RESTORE) {
            progress.report(AppTask.RESTORE, 5, 10)
            progress.running.value shouldBe mapOf(AppTask.RESTORE to TaskCount(5, 10))
        }
    }

    // WorkManager starts a stopped job again while the stopped run may still be ending
    @Test
    fun `a run ending while its rerun is under way leaves the rerun's count, and the last to end takes it`() = runTest {
        val progress = AppTaskProgress()
        val ending = CompletableDeferred<Unit>()
        val rerun = CompletableDeferred<Unit>()
        val first = launch { progress.during(AppTask.TRANSLATION) { ending.await() } }
        val second = launch { progress.during(AppTask.TRANSLATION) { rerun.await() } }
        runCurrent()

        ending.complete(Unit)
        first.join()
        progress.report(AppTask.TRANSLATION, 1, 4)
        val during = progress.running.value
        rerun.complete(Unit)
        second.join()

        during shouldBe mapOf(AppTask.TRANSLATION to TaskCount(1, 4))
        progress.running.value shouldBe emptyMap()
    }

    @Test
    fun `a job shorter than the delay never shows`() = runTest {
        val progress = AppTaskProgress()
        val shown = mutableListOf<BannerTask?>()
        val collector = launch { progress.banner(flowOf(BannerShown(true, true, true, true))).toList(shown) }
        runCurrent()

        progress.during(AppTask.MANGA_UPDATE) { advanceTimeBy(SHOW_DELAY_MS / 2) }
        advanceTimeBy(SHOW_DELAY_MS * 2)
        collector.cancel()

        shown shouldBe listOf(null)
    }

    @Test
    fun `a longer job shows once the delay passes`() = runTest {
        val progress = AppTaskProgress()
        val shown = mutableListOf<BannerTask?>()
        val collector = launch { progress.banner(flowOf(BannerShown(true, true, true, true))).toList(shown) }
        val release = CompletableDeferred<Unit>()
        val job = launch { progress.during(AppTask.MANGA_UPDATE) { release.await() } }
        runCurrent()

        advanceTimeBy(SHOW_DELAY_MS + 1)
        release.complete(Unit)
        job.join()
        runCurrent()
        collector.cancel()

        shown shouldBe listOf(BannerTask.Updating(null), null)
    }
}
