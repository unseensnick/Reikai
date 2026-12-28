package reikai.data.recovery

import android.app.Application
import android.content.ClipData
import android.content.Intent
import androidx.core.net.toUri
import androidx.test.core.app.ApplicationProvider
import eu.kanade.tachiyomi.ui.reader.ReaderActivity
import io.kotest.matchers.shouldBe
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import reikai.domain.entry.EntryId
import reikai.presentation.reader.readEntryId
import reikai.presentation.recovery.RecoveryActivity
import reikai.util.MainActivityTarget
import tachiyomi.core.common.Constants

@RunWith(RobolectricTestRunner::class)
class PendingLaunchTest {
    private val app get() = ApplicationProvider.getApplicationContext<Application>()

    @Test
    fun `a shortcut keeps its target without forwarding another activity or grants`() {
        val original = Intent(Intent.ACTION_VIEW).apply {
            setClass(app, RecoveryActivity::class.java)
            action = Constants.SHORTCUT_MANGA
            putExtra(Constants.MANGA_EXTRA, 87L)
            putExtra(Intent.EXTRA_INTENT, Intent(Intent.ACTION_VIEW))
            addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            clipData = ClipData.newRawUri("book", "content://books/1".toUri())
        }

        val resumed = requireNotNull(pendingLaunch(app, MainActivityTarget::class.java, original))

        resumed.component?.className shouldBe MainActivityTarget::class.java.name
        resumed.action shouldBe Constants.SHORTCUT_MANGA
        resumed.getLongExtra(Constants.MANGA_EXTRA, -1L) shouldBe 87L
        resumed.hasExtra(Intent.EXTRA_INTENT) shouldBe false
        resumed.flags shouldBe 0
        resumed.clipData shouldBe null
        pendingLaunch(app, RecoveryActivity::class.java, original) shouldBe null
    }

    @Test
    fun `a novel reader launch keeps its type and chapter across an ordinary check`() {
        val original = ReaderActivity.newNovelIntent(app, novelId = 19L, chapterId = 42L)

        val resumed = requireNotNull(pendingLaunch(app, ReaderActivity::class.java, original))

        resumed.readEntryId() shouldBe EntryId.Novel(19L)
        resumed.getLongExtra("chapter", -1L) shouldBe 42L
    }
}
