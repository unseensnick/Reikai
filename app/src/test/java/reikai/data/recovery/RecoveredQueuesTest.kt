package reikai.data.recovery

import android.content.Context
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import reikai.data.export.ExportWork
import reikai.translate.QueueEntry
import reikai.translate.TranslationQueueFile
import java.io.File
import java.util.UUID

class RecoveredQueuesTest {
    @Test
    fun `restoring cannot reuse export ids or authority to pay for a translation`(@TempDir dir: File) = runTest {
        val context = mockk<Context> {
            every { filesDir } returns dir
            every { noBackupFilesDir } returns dir
        }
        val work = UUID.randomUUID()
        val original = listOf(QueueEntry(1, 1, 10, 1, asked = "agreed"))
        TranslationQueueFile(context).save(original) shouldBe true
        ExportWork.entries.forEach { it.ids(context).write(work, listOf(10L)) }

        mockkObject(DatabaseRecovery.Companion)
        try {
            every { DatabaseRecovery.queueStore(any()) } answers { firstArg<String>() + "-restored" }
            val queue = TranslationQueueFile(context)
            queue.load() shouldBe emptyList()
            queue.save(listOf(QueueEntry(1, 1, 10, 1))) shouldBe true
            ExportWork.entries.forEach {
                it.ids(context).read(work) shouldBe null
                it.ids(context).write(work, listOf(11L))
            }
        } finally {
            unmockkObject(DatabaseRecovery.Companion)
        }
        TranslationQueueFile(context).load() shouldBe original
        ExportWork.entries.forEach { it.ids(context).read(work) shouldBe listOf(10L) }
    }
}
