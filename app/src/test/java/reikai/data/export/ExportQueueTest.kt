package reikai.data.export

import android.content.Context
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.UUID

/** Queueing an export: its ids are saved where its work reads them, and no other export's are lost meanwhile. */
class ExportQueueTest {

    @TempDir
    lateinit var dir: File

    private fun ids(noBackupDir: File) =
        ExportIds(mockk<Context> { every { noBackupFilesDir } returns noBackupDir }, "test-export")

    /** WorkManager lists a request as unfinished only once its enqueue completes, and the next prune asks it. */
    @Test
    fun `an export queued while another is still enqueuing keeps the other's novels`() = runTest {
        val ids = ids(dir)
        val unfinished = mutableSetOf<UUID>()
        val firstEnqueued = CompletableDeferred<Unit>()
        val first = UUID.randomUUID()
        val second = UUID.randomUUID()

        launch {
            val _ = ExportWork.EPUB.queue(ids, first, listOf(1L), { unfinished.toSet() }) {
                firstEnqueued.await()
                unfinished += first
            }
        }
        runCurrent()
        launch {
            val _ = ExportWork.EPUB.queue(ids, second, listOf(2L), { unfinished.toSet() }) {
                unfinished +=
                    second
            }
        }
        runCurrent()
        firstEnqueued.complete(Unit)
        advanceUntilIdle()

        ids.read(first) shouldBe listOf(1L)
    }

    @Test
    fun `an export whose novels cannot be saved is not queued`() = runTest {
        // A file where the folder should be, so the novels cannot be written under it.
        val blocked = File(dir, "blocked").apply { writeText("") }
        var enqueued = false

        val queued = ExportWork.EPUB.queue(ids(blocked), UUID.randomUUID(), listOf(1L), { emptySet() }) {
            enqueued = true
        }

        (queued to enqueued) shouldBe (false to false)
    }
}
