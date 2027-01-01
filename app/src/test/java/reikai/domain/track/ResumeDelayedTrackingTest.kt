package reikai.domain.track

import android.content.Context
import androidx.work.ExistingWorkPolicy
import androidx.work.ListenableWorker
import androidx.work.OneTimeWorkRequest
import eu.kanade.domain.track.store.DelayedTrackingStore
import eu.kanade.tachiyomi.util.system.workManager
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import reikai.novel.download.FakeSharedPreferences

/** A job gives up after a few tries, and progress read offline then waited for another push to fail. */
class ResumeDelayedTrackingTest {

    private val scheduled = mutableListOf<ExistingWorkPolicy>()
    private val context = mockk<Context> {
        every { getSharedPreferences(any(), any()) } returns FakeSharedPreferences()
    }
    private val queue = DelayedTrackingStore(context)

    @BeforeEach
    fun setUp() {
        mockkStatic(EXTENSIONS)
        every { context.workManager } returns mockk {
            every { enqueueUniqueWork("tag", any(), any<OneTimeWorkRequest>()) } answers {
                scheduled += secondArg<ExistingWorkPolicy>()
                mockk()
            }
        }
    }

    @AfterEach
    fun tearDown() = unmockkStatic(EXTENSIONS)

    /** Kept, or opening the app would start a waiting retry's tries over each time. */
    @Test
    fun `progress still waiting is scheduled again beside a retry already waiting`() {
        queue.add(1L, 3.0, "title")

        resumeDelayedTracking<ListenableWorker>(context, "tag", queue)

        scheduled shouldBe listOf(ExistingWorkPolicy.KEEP)
    }

    @Test
    fun `an empty queue schedules nothing`() {
        resumeDelayedTracking<ListenableWorker>(context, "tag", queue)

        scheduled shouldBe emptyList()
    }

    private companion object {
        const val EXTENSIONS = "eu.kanade.tachiyomi.util.system.WorkManagerExtensionsKt"
    }
}
