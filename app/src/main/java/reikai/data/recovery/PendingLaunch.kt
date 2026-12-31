package reikai.data.recovery

import android.app.Activity
import android.app.SearchManager
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.IntentCompat
import eu.kanade.tachiyomi.ui.main.MainActivity
import eu.kanade.tachiyomi.ui.reader.ReaderActivity
import eu.kanade.tachiyomi.ui.setting.track.TrackLoginActivity
import eu.kanade.tachiyomi.ui.setting.track.TrackerWebViewLoginActivity
import eu.kanade.tachiyomi.ui.webview.WebViewActivity
import exh.md.MangaDexLoginActivity
import exh.ui.intercept.InterceptActivity
import reikai.data.notification.OpenChapterNoticeActivity
import reikai.data.notification.copyNoticeFrom
import reikai.presentation.reader.EXTRA_FOLLOW_SESSION
import reikai.presentation.reader.EXTRA_LAUNCH_PAGE
import reikai.presentation.reader.EXTRA_NOVEL_SEARCH_PREVIEW
import reikai.presentation.reader.EXTRA_NOVEL_START_POSITION
import reikai.presentation.reader.EXTRA_SOURCE_SCOPED
import reikai.presentation.reader.putEntryId
import reikai.presentation.reader.readEntryId
import reikai.presentation.recovery.RecoveryActivity
import reikai.util.MainActivityTarget
import tachiyomi.core.common.Constants

/** Rebuild the original route only. Never dispatch an intent supplied by another app. */
internal fun pendingLaunch(context: Context, target: Class<out Activity>, original: Intent): Intent? {
    if (target == WebViewActivity::class.java) {
        val route = original.getStringExtra(WebViewActivity.ROUTE_KEY) ?: return null
        return Intent(context, target).putExtra(WebViewActivity.ROUTE_KEY, route)
    }
    if (target == TrackerWebViewLoginActivity::class.java) {
        val tracker = original.getLongExtra(TrackerWebViewLoginActivity.TRACKER_ID, -1L)
        return TrackerWebViewLoginActivity.newIntent(context, tracker)
    }
    if (target != MainActivityTarget::class.java && target != ReaderActivity::class.java &&
        target != InterceptActivity::class.java && target != TrackLoginActivity::class.java &&
        target != MangaDexLoginActivity::class.java && target != OpenChapterNoticeActivity::class.java
    ) {
        return null
    }
    return Intent(context, target).apply {
        action = original.action
        original.categories?.filter { it.startsWith("reikai.library.") }?.forEach { addCategory(it) }
        if (target == OpenChapterNoticeActivity::class.java) {
            copyNoticeFrom(original)
            return@apply
        }
        val _ = setDataAndType(original.data, original.type)
        if (target == ReaderActivity::class.java || target == MainActivityTarget::class.java) {
            val _ = original.readEntryId()?.let { putEntryId(it) }
        }
        if (target == ReaderActivity::class.java) {
            for (key in listOf("manga", "chapter", EXTRA_NOVEL_START_POSITION)) {
                if (original.hasExtra(key)) putExtra(key, original.getLongExtra(key, -1L))
            }
            if (original.hasExtra(EXTRA_LAUNCH_PAGE)) {
                putExtra(EXTRA_LAUNCH_PAGE, original.getIntExtra(EXTRA_LAUNCH_PAGE, 0))
            }
            for (key in listOf(EXTRA_FOLLOW_SESSION, EXTRA_SOURCE_SCOPED, EXTRA_NOVEL_SEARCH_PREVIEW)) {
                if (original.getBooleanExtra(key, false)) putExtra(key, true)
            }
        }
        if (target == MainActivityTarget::class.java) {
            for (key in listOf(Constants.MANGA_EXTRA, Constants.NOVEL_EXTRA)) {
                if (original.hasExtra(key)) putExtra(key, original.getLongExtra(key, -1L))
            }
            for (key in listOf(
                Constants.CONTENT_TYPE_EXTRA,
                Constants.NOVEL_SOURCE_EXTRA,
                Constants.NOVEL_URL_EXTRA,
                SearchManager.QUERY,
                MainActivity.INTENT_SEARCH_FILTER,
                Intent.EXTRA_TEXT,
            )) {
                original.getStringExtra(key)?.let { putExtra(key, it) }
            }
            // A View chapters tap dismisses its own notice and, for the last child, the group summary.
            if (action == Constants.SHORTCUT_MANGA || action == Constants.SHORTCUT_NOVEL) {
                for (key in listOf("notificationId", "groupId")) {
                    if (original.hasExtra(key)) putExtra(key, original.getIntExtra(key, -1))
                }
                original.getStringExtra("notificationTag")?.let { putExtra("notificationTag", it) }
            }
            carrySharedFiles(original)
        }
    }
}

// The sending activity's temporary grant ends when it finishes. Rebuild a URI-only clip for each
// handoff, limited to the files being opened and the read access the sender actually supplied.
private fun Intent.carrySharedFiles(original: Intent) {
    val files = when (action) {
        Intent.ACTION_VIEW -> listOfNotNull(original.data)
        Intent.ACTION_SEND -> listOfNotNull(
            IntentCompat.getParcelableExtra(original, Intent.EXTRA_STREAM, Uri::class.java),
        )
        Intent.ACTION_SEND_MULTIPLE ->
            IntentCompat.getParcelableArrayListExtra(original, Intent.EXTRA_STREAM, Uri::class.java).orEmpty()
        else -> return
    }.filter { it.scheme == "content" }
    if (files.isEmpty()) return

    // A read flag also applies to Intent.data. A share only opens EXTRA_STREAM.
    if (action != Intent.ACTION_VIEW) {
        val _ = setDataAndType(null, original.type)
        if (action == Intent.ACTION_SEND) {
            putExtra(Intent.EXTRA_STREAM, files.single())
        } else {
            putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(files))
        }
    }
    if (original.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION == 0) return
    val granted = buildSet {
        original.data?.let { add(it) }
        original.clipData?.let { clip ->
            for (i in 0 until clip.itemCount) clip.getItemAt(i).uri?.let { add(it) }
        }
    }
    val readable = files.filter { it in granted }
    if (readable.isEmpty()) return
    clipData = ClipData.newRawUri(null, readable.first()).apply {
        for (i in 1 until readable.size) addItem(ClipData.Item(readable[i]))
    }
    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
}

internal fun recoveryIntent(context: Context, launch: Intent?): Intent =
    Intent(context, RecoveryActivity::class.java).apply {
        putExtra(RecoveryStartup.STARTUP, true)
        addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        launch?.clipData?.let {
            clipData = it
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }
