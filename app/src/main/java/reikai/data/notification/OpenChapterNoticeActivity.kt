package reikai.data.notification

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import mihon.app.di.appGraph
import reikai.data.recovery.RecoveryStartup
import reikai.data.recovery.targetsCurrentLibrary
import tachiyomi.core.common.util.lang.withIOContext

/** Validate before the reader starts a session, which can stop read aloud even before loading a chapter. */
class OpenChapterNoticeActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!RecoveryStartup.isReady) {
            RecoveryStartup.redirect(this)
            finish()
            return
        }
        lifecycleScope.launch {
            try {
                if (!intent.targetsCurrentLibrary(notification = true)) return@launch
                val reader = withIOContext { appGraph.chapterNotice.reader(this@OpenChapterNoticeActivity, intent) }
                if (reader != null && !isFinishing) startActivity(reader)
            } finally {
                finish()
            }
        }
    }
}
