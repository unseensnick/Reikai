package reikai.presentation.reader

import android.accessibilityservice.AccessibilityService
import android.app.ActivityManager
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import app.cash.sqldelight.db.SqlDriver
import ca.mpreg.webgpuviewer.renderer.WebGpuRenderer
import eu.kanade.tachiyomi.ui.reader.ReaderActivity
import eu.kanade.tachiyomi.ui.reader.setting.ReadingMode
import eu.kanade.tachiyomi.ui.reader.viewer.pager.L2RPagerViewer
import eu.kanade.tachiyomi.ui.reader.viewer.webgpu.WebGpuViewer
import eu.kanade.tachiyomi.ui.reader.viewer.webgpu.WebGpuViewerContinuous
import eu.kanade.tachiyomi.ui.reader.viewer.webtoon.WebtoonViewer
import kotlinx.coroutines.runBlocking
import mihon.app.di.appGraph
import mihon.data.database.DatabaseRepositoryImpl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import reikai.domain.reader.ChapterProgress
import reikai.domain.reader.ReaderPosition
import tachiyomi.core.common.preference.Preference
import tachiyomi.data.DatabaseBindings
import tachiyomi.data.chapter.ChapterRepositoryImpl
import tachiyomi.data.manga.MangaRepositoryImpl
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.manga.model.Manga
import tachiyomi.source.local.LocalSource
import java.io.File
import java.util.UUID

/** Uses a disposable installation because changing the local source root affects the whole process. */
@RunWith(Parameterized::class)
class ReaderGpuFallbackTest(private val mode: ReadingMode) {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val graph get() = context.appGraph
    private val undo = mutableListOf<() -> Unit>()

    @Test
    fun homeKeepsTheGpuAndAnActiveFailurePreservesThePageInClassic() {
        assumeTrue(
            context.packageName == "app.reikai.spike" ||
                (
                    context.packageName == "app.reikai.dev" &&
                        InstrumentationRegistry.getArguments().getString("disposableReader") == "true"
                    ),
        )
        val name = "gpu-${UUID.randomUUID()}"
        val root = File(context.cacheDir, name)
        val chapterDir = File(root, "local/$name/1")
        check(chapterDir.mkdirs())
        try {
            writePages(chapterDir)
            temporarily(graph.basePreferences.highQualityRenderer, true)
            temporarily(graph.readerPreferences.showNavigationOverlayNewUser, false)
            temporarily(graph.readerPreferences.showNavigationOverlayOnStart, false)
            temporarily(graph.storagePreferences.baseStorageDirectory, Uri.fromFile(root).toString())
            await("local root") { graph.storageManager.getLocalSourceDirectory()?.findFile(name) != null }
            withChapter(name) { chapter ->
                val intent = ReaderActivity.newIntent(context, chapter.mangaId, chapter.id, page = 0)
                ActivityScenario.launch<ReaderActivity>(intent).use { scenario ->
                    verifySwitch(scenario, chapter.id)
                }
            }
        } finally {
            undo.asReversed().forEach { it() }
            root.deleteRecursively()
        }
    }

    private fun verifySwitch(scenario: ActivityScenario<ReaderActivity>, chapterId: Long) {
        awaitColour(green = false)
        val target = ChapterProgress.Pages(2, PAGE_COUNT)
        scenario.onActivity { activity ->
            val viewport = activity.engine.viewport.value as MangaViewport
            val viewer = viewport.viewer as WebGpuViewer
            assertEquals(mode == ReadingMode.WEBTOON, viewer is WebGpuViewerContinuous)
            viewport.seekTo(target)
        }
        awaitColour(green = true)
        val expected = ReaderPosition(chapterId, target)
        lateinit var task: ActivityManager.AppTask
        lateinit var unavailable: (String?) -> Unit
        scenario.onActivity { activity ->
            assertEquals(expected, activity.viewModel.state.value.position)
            val viewer = (activity.engine.viewport.value as MangaViewport).viewer as WebGpuViewer
            task = activity.getSystemService(ActivityManager::class.java).appTasks.single {
                val info = it.taskInfo ?: return@single false

                @Suppress("DEPRECATION")
                val id = if (Build.VERSION.SDK_INT >= 29) info.taskId else info.id
                id == activity.taskId
            }
            unavailable = checkNotNull(viewer.viewerState.onRenderUnavailable)
        }

        // A surface acquisition can finish as the reader is going into the background.
        assertTrue(instrumentation.uiAutomation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME))
        await("Home stopped the reader") { scenario.state == Lifecycle.State.CREATED }
        unavailable("render surface lost")
        instrumentation.waitForIdleSync()
        // Home puts the whole task behind the launcher. A lifecycle transition alone cannot raise it.
        task.moveToFront()
        await("reader task resumed") { scenario.state == Lifecycle.State.RESUMED }
        awaitColour(green = true)
        scenario.onActivity { activity ->
            assertEquals(expected, activity.viewModel.state.value.position)
            val viewer = (activity.engine.viewport.value as MangaViewport).viewer as WebGpuViewer
            unavailable = checkNotNull(viewer.viewerState.onRenderUnavailable)
        }

        if (lossMode == null) {
            unavailable("render retries exhausted")
        } else {
            checkNotNull(WebGpuRenderer.onDeviceLost).invoke()
        }
        await("classic viewer") {
            var classic = false
            scenario.onActivity { activity ->
                val viewer = (activity.engine.viewport.value as? MangaViewport)?.viewer
                classic = if (mode == ReadingMode.WEBTOON) viewer is WebtoonViewer else viewer is L2RPagerViewer
            }
            classic
        }
        awaitColour(green = true)
        scenario.onActivity { activity ->
            assertEquals(expected, activity.viewModel.state.value.position)
            assertTrue(graph.basePreferences.highQualityRenderer.get())
        }
    }

    private fun <T> temporarily(pref: Preference<T>, value: T) {
        val old = pref.get()
        val wasSet = pref.isSet()
        undo += { if (wasSet) pref.set(old) else pref.delete() }
        pref.set(value)
    }

    private fun writePages(directory: File) {
        val bitmap = Bitmap.createBitmap(320, 960, Bitmap.Config.ARGB_8888)
        try {
            repeat(PAGE_COUNT) { page ->
                bitmap.eraseColor(if (page == 2) Color.GREEN else Color.RED)
                File(directory, "$page.png").outputStream().use {
                    check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
                }
            }
        } finally {
            bitmap.recycle()
        }
    }

    private fun awaitColour(green: Boolean) = await(if (green) "third page" else "first page") {
        val screen = instrumentation.uiAutomation.takeScreenshot() ?: return@await false
        val pixel = screen.getPixel(screen.width / 2, screen.height / 2)
        screen.recycle()
        val difference = Color.green(pixel) - Color.red(pixel)
        if (green) difference > 100 else difference < -100
    }

    private fun await(label: String, ready: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 10_000
        while (!ready()) {
            check(SystemClock.uptimeMillis() < deadline) { "Timed out waiting for $label" }
            SystemClock.sleep(60)
        }
    }

    private fun withChapter(name: String, test: (Chapter) -> Unit) = runBlocking {
        check(graph.getManga.await(name, LocalSource.ID) == null)
        lateinit var driver: SqlDriver
        driver = DatabaseBindings.providesSqlDriver(context, DatabaseRepositoryImpl(lazy { driver }))
        try {
            val db = DatabaseBindings.providesDatabase(driver)
            val series = Manga.create().copy(
                source = LocalSource.ID,
                url = name,
                title = name,
                initialized = true,
                viewerFlags = mode.flagValue.toLong(),
            )
            val manga = MangaRepositoryImpl(db).insertNetworkManga(listOf(series)).single()
            try {
                val chapter = Chapter.create().copy(
                    mangaId = manga.id,
                    url = "$name/1",
                    name = "1",
                    chapterNumber = 1.0,
                )
                test(ChapterRepositoryImpl(db).updateFromRemote(emptyList(), listOf(chapter), emptyList()).single())
            } finally {
                // The repository's bulk removal would also touch unrelated local titles.
                driver.execute(null, "DELETE FROM manga WHERE id = ? AND source_id = ? AND remote_url = ?", 3) {
                    bindLong(0, manga.id)
                    bindLong(1, LocalSource.ID)
                    bindString(2, name)
                }.await()
            }
        } finally {
            driver.close()
        }
    }

    companion object {
        private const val PAGE_COUNT = 5

        @JvmStatic
        @Parameterized.Parameters(name = "{0}")
        fun modes() = lossMode?.let { listOf(it) } ?: listOf(ReadingMode.LEFT_TO_RIGHT, ReadingMode.WEBTOON)

        // A device loss is terminal for a process. Run each such mode in its own instrumentation.
        private val lossMode: ReadingMode?
            get() = when (InstrumentationRegistry.getArguments().getString("readerLoss")) {
                "LEFT_TO_RIGHT" -> ReadingMode.LEFT_TO_RIGHT
                "WEBTOON" -> ReadingMode.WEBTOON
                else -> null
            }
    }
}
