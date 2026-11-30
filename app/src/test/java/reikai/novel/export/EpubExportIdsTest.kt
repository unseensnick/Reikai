package reikai.novel.export

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.kotest.matchers.shouldBe
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.UUID

/** An export's novels outlive the request that names them, however many the library selection holds. */
@RunWith(RobolectricTestRunner::class)
class EpubExportIdsTest {

    private val ids = EpubExportIds(ApplicationProvider.getApplicationContext<Context>())

    @Test
    fun `an export reads back every novel it was started on, past what WorkManager's input holds`() {
        val work = UUID.randomUUID()
        val novels = (1L..2_000L).toList()

        ids.write(work, novels)

        ids.read(work) shouldBe novels
    }

    @Test
    fun `pruning keeps only the novels of exports still to finish`() {
        val queued = UUID.randomUUID()
        val abandoned = UUID.randomUUID()
        ids.write(queued, listOf(1L))
        ids.write(abandoned, listOf(2L))

        ids.prune(setOf(queued))

        (ids.read(queued) to ids.read(abandoned)) shouldBe (listOf(1L) to emptyList())
    }
}
