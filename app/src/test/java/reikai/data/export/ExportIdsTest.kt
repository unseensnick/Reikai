package reikai.data.export

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.RobolectricTestRunner
import java.io.IOException
import java.util.UUID

/** An export's ids outlive the request that names them, however many the library selection holds. */
@RunWith(RobolectricTestRunner::class)
class ExportIdsTest {

    private val ids = ExportIds(ApplicationProvider.getApplicationContext<Context>(), "test-export")

    @Test
    fun `an export reads back every id it was started on, past what WorkManager's input holds`() {
        val work = UUID.randomUUID()
        val novels = (1L..2_000L).toList()

        ids.write(work, novels)

        ids.read(work) shouldBe novels
    }

    @Test
    fun `pruning keeps only the ids of exports still to finish`() {
        val queued = UUID.randomUUID()
        val abandoned = UUID.randomUUID()
        ids.write(queued, listOf(1L))
        ids.write(abandoned, listOf(2L))

        ids.prune(setOf(queued))

        (ids.read(queued) to ids.read(abandoned)) shouldBe (listOf(1L) to null)
    }
}

/** Whether a run's ids stay for WorkManager's rerun, by how the run ended. */
@RunWith(ParameterizedRobolectricTestRunner::class)
class ExportIdsEndTest(private val end: String, private val over: Boolean, private val kept: Boolean) {

    private val ids = ExportIds(ApplicationProvider.getApplicationContext<Context>(), "test-export")

    @Test
    fun `an export's ids stay until a run that is over ends without failing`() = runTest {
        val work = UUID.randomUUID()
        ids.write(work, listOf(1L))

        val _ = runCatching {
            ids.exporting(work, isOver = { over }) {
                when (end) {
                    "stopped" -> throw CancellationException("stopped")
                    "failed" -> throw IOException("failed")
                    else -> Unit
                }
            }
        }

        (ids.read(work) != null) shouldBe kept
    }

    companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}, over {1}: kept {2}")
        fun ends() = listOf(
            // The system stopped it, so WorkManager runs it again from the same input
            arrayOf<Any>("stopped", false, true),
            // The app cancelled it
            arrayOf<Any>("stopped", true, false),
            arrayOf<Any>("finished", true, false),
            // Nothing runs a failed export again, and the next export's prune takes its ids
            arrayOf<Any>("failed", true, true),
        )
    }
}
