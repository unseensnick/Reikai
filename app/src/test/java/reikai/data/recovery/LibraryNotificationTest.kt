package reikai.data.recovery

import android.app.Application
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import eu.kanade.tachiyomi.data.notification.NotificationReceiver
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import reikai.util.MainActivityTarget

@RunWith(RobolectricTestRunner::class)
class LibraryNotificationTest {
    private val app get() = ApplicationProvider.getApplicationContext<Application>()

    @Test
    fun `a notification can act on its own library after a cold check only`() = runTest {
        val notice = shadowOf(NotificationReceiver.clearDownloadsPendingBroadcast(app)).savedIntent
        val state = MutableStateFlow<RecoveryStartup.State>(RecoveryStartup.State.Preparing)
        val waiting = async(start = CoroutineStart.UNDISPATCHED) { notice.awaitLibrary(state) }
        waiting.isCompleted shouldBe false
        state.value = RecoveryStartup.State.Ready
        waiting.await() shouldBe true
        notice.targetsCurrentLibrary("reikai.library.recovered", notification = true) shouldBe false
        state.value = RecoveryStartup.State.Blocked(RecoveryIssue.Review)
        notice.awaitLibrary(state) shouldBe false
        state.value = RecoveryStartup.State.Preparing
        notice.awaitLibrary(state) shouldBe false
    }

    /** Its ids belong to the library it was posted from, so its action would land on other series in this one. */
    @Test
    fun `a notification from a replaced library does not act once the check is done`() = runTest {
        val ready = MutableStateFlow<RecoveryStartup.State>(RecoveryStartup.State.Ready)

        Intent().addCategory("reikai.library.recovered").awaitLibrary(ready) shouldBe false
    }

    @Test
    fun `a pending tap cannot be retargeted after restore`() {
        val old = Intent().forCurrentLibrary()
        val restored = Intent().addCategory("reikai.library.recovered")
        val resumed = checkNotNull(pendingLaunch(app, MainActivityTarget::class.java, old))
        old.filterEquals(restored) shouldBe false
        resumed.targetsCurrentLibrary("reikai.library.recovered") shouldBe false
        restored.targetsCurrentLibrary("reikai.library.recovered") shouldBe true
        Intent().targetsCurrentLibrary("reikai.library.recovered", notification = true) shouldBe false
        Intent().targetsCurrentLibrary("reikai.library.recovered") shouldBe true
    }
}
