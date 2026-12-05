package eu.kanade.tachiyomi.extension.installer

import android.app.Service
import android.net.Uri
import io.kotest.matchers.shouldBe
import io.mockk.mockk
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** The install service starts asynchronously, so an update cancelled first must not install when it queues. */
@RunWith(RobolectricTestRunner::class)
class InstallerCancelTest {

    private class RecordingInstaller(service: Service) : Installer(service) {
        override var ready = true
        val processed = mutableListOf<Long>()

        override fun processEntry(entry: Entry) {
            processed += entry.downloadId
        }
    }

    @Test
    fun `an install cancelled before its service queues it is never processed`() {
        Installer.cancelInstallQueue(DOWNLOAD_ID)
        val installer = RecordingInstaller(mockk(relaxed = true))

        installer.addToQueue(DOWNLOAD_ID, Uri.parse("content://extension.apk"))

        installer.processed shouldBe emptyList()
        installer.onDestroy()
    }

    private companion object {
        const val DOWNLOAD_ID = 42L
    }
}
