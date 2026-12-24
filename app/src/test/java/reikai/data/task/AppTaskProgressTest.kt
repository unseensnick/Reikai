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
        shown: BannerShown = BannerShown(true, true, true, true),
    ) = bannerTask(running.toMap(), shown)

    @Test
    fun `the manga and novel updates show as one percent of all their series`() {
        banner(AppTask.MANGA_UPDATE to TaskCount(1, 2), AppTask.NOVEL_UPDATE to TaskCount(1, 6)) shouldBe
            BannerTask.Updating(0.25f)
    }

    // Every job runs, each a different way along; each switched off in turn gives way to the next
    @ParameterizedTest(name = "update {0}, restore {1}, extensions {2}, translation {3}: {4} at {5}")
    @CsvSource(
        "true, true, true, true, Updating, 0.1",
        "false, true, true, true, Restoring, 0.2",
        "false, false, true, true, UpdatingExtensions, 0.3",
        "false, false, false, true, Translating, 0.4",
        "false, false, false, false, , ",
    )
    fun `the banner shows the first job its settings let through, at its own percent, translation last`(
        updating: Boolean,
        restoring: Boolean,
        extensions: Boolean,
        translating: Boolean,
        name: String?,
        progress: Float?,
    ) {
        val task = banner(
            AppTask.TRANSLATION to TaskCount(4, 10),
            AppTask.EXTENSION_UPDATE to TaskCount(3, 10),
            AppTask.RESTORE to TaskCount(2, 10),
            AppTask.NOVEL_UPDATE to TaskCount(1, 10),
            shown = BannerShown(updating, restoring, extensions, translating),
        )

        (task?.let { it::class.simpleName } to task?.progress) shouldBe (name to progress)
    }

    @Test
    fun `a job that has not counted its work shows no percent`() {
        banner(AppTask.MANGA_UPDATE to TaskCount(0, 0)) shouldBe BannerTask.Updating(null)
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
