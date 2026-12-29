package reikai.data.recovery

import android.app.Application
import android.content.ClipData
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.core.content.IntentCompat
import androidx.core.net.toUri
import androidx.test.core.app.ApplicationProvider
import eu.kanade.tachiyomi.data.notification.NotificationReceiver
import eu.kanade.tachiyomi.ui.reader.ReaderActivity
import eu.kanade.tachiyomi.ui.setting.track.TrackerWebViewLoginActivity
import eu.kanade.tachiyomi.ui.webview.WebViewActivity
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import reikai.data.notification.NovelNewChaptersNotice
import reikai.domain.entry.EntryId
import reikai.domain.novel.model.Novel
import reikai.presentation.reader.readEntryId
import reikai.presentation.recovery.RecoveryActivity
import reikai.util.MainActivityTarget
import tachiyomi.core.common.Constants
import tachiyomi.domain.manga.model.Manga

@RunWith(RobolectricTestRunner::class)
class PendingLaunchTest {
    private val app get() = ApplicationProvider.getApplicationContext<Application>()

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `an ordinary cold check restores the saved chapter before opening the reader`() = runTest {
        val saved = Bundle()
        val original = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        RecoveryStartup.start(this, check = false, prepare = { null }) {}
        RecoveryStartup.openWhenReady(original.get(), null) {
            original.get().savedStateRegistry.registerSavedStateProvider("reader") {
                Bundle().apply { putLong("chapter", 14L) }
            }
        }
        shadowOf(Looper.getMainLooper()).idle()
        original.pause().saveInstanceState(saved).stop().destroy()

        val check = CompletableDeferred<RecoveryIssue?>()
        RecoveryStartup.start(this, check = true, prepare = { check.await() }) {}
        val restarted = Robolectric.buildActivity(ComponentActivity::class.java).create(saved).start().resume()
        var chapter: Long? = null
        RecoveryStartup.openWhenReady(restarted.get(), saved) {
            chapter = restarted.get().savedStateRegistry.consumeRestoredStateForKey("reader")?.getLong("chapter")
        }
        runCurrent()
        shadowOf(Looper.getMainLooper()).idle()
        chapter shouldBe null

        val _ = check.complete(null)
        runCurrent()
        shadowOf(Looper.getMainLooper()).idle()
        chapter shouldBe 14L
        restarted.pause().stop().destroy()
        Unit
    }

    @Test
    fun `a cold check keeps only the web route or tracker id`() {
        val page = WebViewActivity.newNovelChapterIntent(app, "https://example.org/", "Book", 4, 5, "s")
        page.putExtra(Intent.EXTRA_INTENT, Intent(Intent.ACTION_VIEW))
        val login = TrackerWebViewLoginActivity.newIntent(app, 42)
        login.putExtra(Intent.EXTRA_TEXT, "ignored")

        val resumed = requireNotNull(pendingLaunch(app, WebViewActivity::class.java, page))
        val tracker = requireNotNull(pendingLaunch(app, TrackerWebViewLoginActivity::class.java, login))

        resumed.getStringExtra("route_key") shouldBe checkNotNull(page.getStringExtra("route_key"))
        resumed.hasExtra(Intent.EXTRA_INTENT) shouldBe false
        tracker.getLongExtra("tracker_id", -1L) shouldBe 42L
        tracker.hasExtra(Intent.EXTRA_TEXT) shouldBe false
    }

    @Test
    fun `a shortcut keeps its target without forwarding another activity or grants`() {
        val original = Intent(Intent.ACTION_VIEW).apply {
            setClass(app, RecoveryActivity::class.java)
            action = Constants.SHORTCUT_MANGA
            putExtra(Constants.MANGA_EXTRA, 87L)
            putExtra(Intent.EXTRA_INTENT, Intent(Intent.ACTION_VIEW))
            addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addCategory("reikai.library.generation")
            addCategory(Intent.CATEGORY_BROWSABLE)
            clipData = ClipData.newRawUri("book", "content://books/1".toUri())
        }

        val resumed = requireNotNull(pendingLaunch(app, MainActivityTarget::class.java, original))

        resumed.component?.className shouldBe MainActivityTarget::class.java.name
        resumed.action shouldBe Constants.SHORTCUT_MANGA
        resumed.getLongExtra(Constants.MANGA_EXTRA, -1L) shouldBe 87L
        resumed.hasExtra(Intent.EXTRA_INTENT) shouldBe false
        resumed.flags shouldBe 0
        resumed.clipData shouldBe null
        resumed.categories shouldBe setOf("reikai.library.generation")
        recoveryIntent(app, resumed).clipData shouldBe null
        pendingLaunch(app, RecoveryActivity::class.java, original) shouldBe null
    }

    @Test
    fun `a title tap still dismisses its own notification and summary after a cold check`() {
        val manga = Manga.create().copy(id = 5L)
        val novel = Novel.create().copy(id = 5L)
        val mangaTap = shadowOf(NotificationReceiver.openChapterPendingActivity(app, manga, 42)).savedIntent
        val novelTap = shadowOf(NotificationReceiver.openNovelPendingActivity(app, novel)).savedIntent

        val comic = requireNotNull(pendingLaunch(app, MainActivityTarget::class.java, mangaTap))
        val book = requireNotNull(pendingLaunch(app, MainActivityTarget::class.java, novelTap))

        comic.getIntExtra("notificationId", -1) shouldBe manga.id.hashCode()
        comic.getIntExtra("groupId", -1) shouldBe 42
        comic.hasExtra("notificationTag") shouldBe false
        book.getIntExtra("notificationId", -1) shouldBe NovelNewChaptersNotice.id(novel.id)
        book.getIntExtra("groupId", -1) shouldBe NovelNewChaptersNotice.SUMMARY_ID
        book.getStringExtra("notificationTag") shouldBe NovelNewChaptersNotice.TAG
    }

    @Test
    fun `open with keeps a temporary read grant on both handoffs`() {
        val uri = "content://books/1".toUri()
        val original = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/epub+zip")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
            addFlags(Intent.FLAG_GRANT_PREFIX_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            clipData = ClipData.newRawUri(null, "content://books/other".toUri())
        }
        val resumed = checkHandoffs(original, listOf(uri))
        resumed.data shouldBe uri
        resumed.type shouldBe "application/epub+zip"
        resumed.flags shouldBe Intent.FLAG_GRANT_READ_URI_PERMISSION
    }

    @Test
    fun `a single share carries only its stream and no unrelated data or nested intent`() {
        val uri = "content://books/1".toUri()
        val original = Intent(Intent.ACTION_SEND).apply {
            data = "content://other/1".toUri()
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            clipData = ClipData.newRawUri(null, uri).apply {
                addItem(ClipData.Item(Intent(Intent.ACTION_VIEW)))
            }
        }
        val resumed = checkHandoffs(original, listOf(uri))
        resumed.data shouldBe null
        IntentCompat.getParcelableExtra(resumed, Intent.EXTRA_STREAM, Uri::class.java) shouldBe uri
    }

    @Test
    fun `multiple shares limit grants to the intersection of streams and granted files`() {
        val a = "content://books/1".toUri()
        val b = "content://books/2".toUri()
        val ungranted = "content://books/3".toUri()
        val original = Intent(Intent.ACTION_SEND_MULTIPLE).apply {
            putParcelableArrayListExtra(Intent.EXTRA_STREAM, arrayListOf(a, "file:///book".toUri(), b, ungranted))
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            clipData = ClipData.newRawUri(null, b).apply {
                addItem(ClipData.Item(a))
                addItem(ClipData.Item("content://other/1".toUri()))
            }
        }
        val resumed = checkHandoffs(original, listOf(a, b))
        IntentCompat.getParcelableArrayListExtra(resumed, Intent.EXTRA_STREAM, Uri::class.java) shouldBe
            listOf(a, b, ungranted)
    }

    @Test
    fun `a write grant does not confer read access`() {
        val original = Intent(Intent.ACTION_VIEW, "content://books/1".toUri())
            .addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        val resumed = requireNotNull(pendingLaunch(app, MainActivityTarget::class.java, original))
        resumed.flags shouldBe 0
        resumed.clipData shouldBe null
        recoveryIntent(app, resumed).clipData shouldBe null
    }

    private fun checkHandoffs(original: Intent, expected: List<Uri>): Intent {
        val resumed = requireNotNull(pendingLaunch(app, MainActivityTarget::class.java, original))
        val bridge = recoveryIntent(app, resumed)
        bridge.component?.className shouldBe RecoveryActivity::class.java.name
        bridge.flags shouldBe (
            Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
        for (handoff in listOf(bridge, resumed)) {
            val clip = requireNotNull(handoff.clipData)
            List(clip.itemCount) { clip.getItemAt(it).uri } shouldBe expected
        }
        return resumed
    }

    @Test
    fun `a novel reader launch keeps its type and chapter across an ordinary check`() {
        val original = ReaderActivity.newNovelIntent(app, novelId = 19L, chapterId = 42L)

        val resumed = requireNotNull(pendingLaunch(app, ReaderActivity::class.java, original))

        resumed.readEntryId() shouldBe EntryId.Novel(19L)
        resumed.getLongExtra("chapter", -1L) shouldBe 42L
    }
}
