package reikai.data.backup

import android.content.Context
import androidx.core.net.toFile
import androidx.core.net.toUri
import androidx.test.core.app.ApplicationProvider
import androidx.work.WorkManager
import eu.kanade.tachiyomi.data.backup.restore.BackupRestoreWorker
import eu.kanade.tachiyomi.util.system.workManager
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** A restore reads the app's own copy of the picked file, which outlives the screen that made it. */
@RunWith(RobolectricTestRunner::class)
class StagedRestoreFilesTest {

    @get:Rule
    val folder = TemporaryFolder()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val staged = StagedRestoreFiles(context)
    private var pending = false

    @Before
    fun setUp() {
        mockkStatic(WORK_MANAGER_EXTENSIONS)
        every { any<Context>().workManager } returns mockk<WorkManager>()
        mockkObject(BackupRestoreWorker.Companion)
        coEvery { BackupRestoreWorker.isPending(any()) } answers { pending }
    }

    @After
    fun tearDown() {
        unmockkObject(BackupRestoreWorker.Companion)
        unmockkStatic(WORK_MANAGER_EXTENSIONS)
    }

    @Test
    fun `a staged copy holds the picked file's bytes in the app's own storage`() = runTest {
        val picked = folder.newFile("backup.tachibk").apply { writeBytes(BYTES) }

        val copy = staged.stage(picked.toUri()).toFile()

        (copy.readBytes().toList() to copy.startsWith(context.noBackupFilesDir)) shouldBe (BYTES.toList() to true)
    }

    @Test
    fun `staging again deletes a copy no restore took`() = runTest {
        val picked = folder.newFile("backup.tachibk").apply { writeBytes(BYTES) }
        val abandoned = staged.stage(picked.toUri()).toFile()

        staged.stage(picked.toUri())

        abandoned.exists() shouldBe false
    }

    @Test
    fun `staging again keeps the copy a queued restore still reads`() = runTest {
        val picked = folder.newFile("backup.tachibk").apply { writeBytes(BYTES) }
        val queued = staged.stage(picked.toUri()).toFile()
        pending = true

        staged.stage(picked.toUri())

        queued.exists() shouldBe true
    }

    @Test
    fun `the repos kept beside a staged copy reach its restore, however many a backup lists`() = runTest {
        val copy = staged.stage(folder.newFile("backup.tachibk").apply { writeBytes(BYTES) }.toUri())
        // Over the 10 KB WorkManager's input holds, which this many overflowed when it carried them.
        val trusted = ApprovedRepos(apps = (1..100).associate { "https://repo$it.example/index.min.json" to KEY })

        staged.keepTrusted(copy, trusted)

        staged.trustedFor(copy) shouldBe trusted
    }

    @Test
    fun `discarding a staged copy deletes the repos kept beside it`() = runTest {
        val copy = staged.stage(folder.newFile("backup.tachibk").apply { writeBytes(BYTES) }.toUri())
        staged.keepTrusted(copy, ApprovedRepos(plugins = setOf("https://plugins.example/index.json")))

        staged.discard(copy)

        copy.toFile().parentFile!!.listFiles()!!.toList() shouldBe emptyList()
    }

    @Test
    fun `discarding never deletes a file the app did not stage`() {
        val picked = folder.newFile("backup.tachibk").apply { writeBytes(BYTES) }

        staged.discard(picked.toUri())

        picked.exists() shouldBe true
    }

    private companion object {
        val BYTES = byteArrayOf(1, 2, 3, 4)
        val KEY = (1..32).joinToString(":") { "AB" }
        const val WORK_MANAGER_EXTENSIONS = "eu.kanade.tachiyomi.util.system.WorkManagerExtensionsKt"
    }
}
