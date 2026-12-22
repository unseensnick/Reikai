package reikai.translate.page

import android.app.Application
import android.app.Notification
import android.content.Context
import android.net.Uri
import androidx.work.WorkInfo
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.util.system.cancelNotification
import eu.kanade.tachiyomi.util.system.notificationBuilder
import eu.kanade.tachiyomi.util.system.notify
import eu.kanade.tachiyomi.util.system.setForegroundSafely
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.runs
import io.mockk.unmockkAll
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import mihon.app.di.AppGraph
import mihon.core.metro.GraphProvider
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import reikai.data.export.ExportWork
import reikai.novel.export.writeBookNamed
import reikai.translate.ExportedAs
import tachiyomi.core.common.i18n.pluralStringResource
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.chapter.repository.ChapterRepository
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.repository.MangaRepository
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream
import java.util.UUID

/** The CBZ export's worker as WorkManager runs it: only the disk, the notices and the page writing are faked. */
class MangaPagesExportWorkerTest {

    @TempDir
    lateinit var dir: File

    private val work = UUID.randomUUID()
    private val app = mockk<Application>(relaxed = true, moreInterfaces = arrayOf(GraphProvider::class))
    private val manga = Manga.create().copy(id = 1L, title = "Manga")
    private val chapters = listOf(10L, 11L).map { Chapter.create().copy(id = it, mangaId = 1L, name = "Ch $it") }
    private val names = mutableListOf<String>()

    // What writing a chapter does, the first a system stop by default
    private var writing: (MangaPagesExportWorker) -> Unit = {}

    @BeforeEach
    fun setUp() {
        every { app.applicationContext } returns app
        every { app.noBackupFilesDir } returns dir
        mockkStatic(Uri::class, UniFile::class)
        every { Uri.parse(any()) } returns mockk()
        every { UniFile.fromUri(any(), any()) } returns mockk(relaxed = true)
        mockkStatic(NOTIFICATIONS, WORK, LOCALIZE, FILES)
        every { any<Context>().notify(any<Int>(), any<String>(), any()) } just runs
        every { any<Context>().notify(any<Int>(), any<Notification>()) } just runs
        every { any<Context>().cancelNotification(any()) } just runs
        every { any<Context>().notificationBuilder(any(), any()) } returns mockk(relaxed = true)
        every { any<Context>().stringResource(any()) } returns "Translated"
        every { any<Context>().pluralStringResource(any(), any(), *anyVararg()) } returns ""
        coEvery { any<MangaPagesExportWorker>().setForegroundSafely() } just runs
        coEvery { any<UniFile>().writeBookNamed(any(), capture(names), any()) } coAnswers {
            @Suppress("UNCHECKED_CAST")
            (args[3] as suspend (OutputStream) -> Unit)(ByteArrayOutputStream())
        }
        ExportWork.PAGES.ids(app).write(work, chapters.map { it.id })
    }

    @AfterEach
    fun tearDown() = unmockkAll()

    private fun worker(): MangaPagesExportWorker {
        val export = mockk<TranslatedPagesExport>()
        lateinit var worker: MangaPagesExportWorker
        coEvery { export.write(any(), any(), any(), any()) } answers {
            writing(worker)
            TranslatedPagesExport.Written(1, ExportedAs.TRANSLATION)
        }
        val graph = mockk<AppGraph>()
        every { graph.inject(any<MangaPagesExportWorker>()) } answers {
            firstArg<MangaPagesExportWorker>().apply {
                set("mangas", mockk<MangaRepository> { coEvery { getMangaById(1L) } returns manga })
                set(
                    "chapters",
                    mockk<ChapterRepository> {
                        chapters.forEach { chapter -> coEvery { getChapterById(chapter.id) } returns chapter }
                    },
                )
                set("export", export)
            }
        }
        @Suppress("UNCHECKED_CAST")
        every { (app as GraphProvider<AppGraph>).graph } returns graph
        val params = mockk<WorkerParameters>(relaxed = true) {
            every { id } returns work
            every { inputData } returns workDataOf("target" to "content://folder")
        }
        return MangaPagesExportWorker(app, params).also { worker = it }
    }

    // WorkManager runs a worker the system stopped again from the same input, which must still name its chapters
    @Test
    fun `an export the system stops keeps its chapters for the run that follows`() = runTest {
        writing = { worker ->
            worker.stop(WorkInfo.STOP_REASON_TIMEOUT)
            throw CancellationException("stopped")
        }

        val _ = runCatching { worker().doWork() }

        ExportWork.PAGES.ids(app).read(work) shouldBe chapters.map { it.id }
    }

    // A rerun that found its chapters gone used to report success with nothing written
    @Test
    fun `an export whose chapters are gone fails rather than report nothing exported`() = runTest {
        ExportWork.PAGES.ids(app).delete(work)

        val result = worker().doWork()

        (result to names) shouldBe (androidx.work.ListenableWorker.Result.failure() to emptyList<String>())
    }

    @Test
    fun `a translated pages export names each chapter's file translated`() = runTest {
        val _ = worker().doWork()

        names shouldBe listOf("Manga - Ch 10 (Translated).cbz", "Manga - Ch 11 (Translated).cbz")
    }

    private fun MangaPagesExportWorker.set(name: String, value: Any) {
        MangaPagesExportWorker::class.java.getDeclaredField(name).apply { isAccessible = true }.set(this, value)
    }

    private companion object {
        const val NOTIFICATIONS = "eu.kanade.tachiyomi.util.system.NotificationExtensionsKt"
        const val WORK = "eu.kanade.tachiyomi.util.system.WorkManagerExtensionsKt"
        const val LOCALIZE = "tachiyomi.core.common.i18n.LocalizeKt"
        const val FILES = "reikai.novel.export.EpubExportFilesKt"
    }
}
