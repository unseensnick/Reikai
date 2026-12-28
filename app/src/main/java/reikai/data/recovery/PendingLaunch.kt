package reikai.data.recovery

import android.app.Activity
import android.app.SearchManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.IntentCompat
import eu.kanade.tachiyomi.ui.main.MainActivity
import eu.kanade.tachiyomi.ui.reader.ReaderActivity
import eu.kanade.tachiyomi.ui.setting.track.TrackLoginActivity
import exh.md.MangaDexLoginActivity
import exh.ui.intercept.InterceptActivity
import reikai.presentation.reader.EXTRA_FOLLOW_SESSION
import reikai.presentation.reader.EXTRA_LAUNCH_PAGE
import reikai.presentation.reader.EXTRA_NOVEL_SEARCH_PREVIEW
import reikai.presentation.reader.EXTRA_NOVEL_START_POSITION
import reikai.presentation.reader.EXTRA_SOURCE_SCOPED
import reikai.presentation.reader.putEntryId
import reikai.presentation.reader.readEntryId
import reikai.util.MainActivityTarget
import tachiyomi.core.common.Constants

/** Rebuild the original route only. Never dispatch an intent supplied by another app or pass along its grants. */
internal fun pendingLaunch(context: Context, target: Class<out Activity>, original: Intent): Intent? {
    if (target != MainActivityTarget::class.java && target != ReaderActivity::class.java &&
        target != InterceptActivity::class.java && target != TrackLoginActivity::class.java &&
        target != MangaDexLoginActivity::class.java
    ) {
        return null
    }
    return Intent(context, target).apply {
        action = original.action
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
            when (action) {
                Intent.ACTION_SEND -> IntentCompat.getParcelableExtra(original, Intent.EXTRA_STREAM, Uri::class.java)
                    ?.takeIf { it.scheme == "content" }?.let { putExtra(Intent.EXTRA_STREAM, it) }
                Intent.ACTION_SEND_MULTIPLE -> {
                    val streams = IntentCompat.getParcelableArrayListExtra(
                        original,
                        Intent.EXTRA_STREAM,
                        Uri::class.java,
                    )
                    streams?.filter { it.scheme == "content" }?.let {
                        putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(it))
                    }
                }
            }
        }
    }
}
