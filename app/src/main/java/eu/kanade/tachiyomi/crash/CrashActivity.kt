package eu.kanade.tachiyomi.crash

import android.content.Intent
import android.os.Bundle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.view.WindowCompat
import androidx.lifecycle.lifecycleScope
import eu.kanade.presentation.crash.CrashScreen
import eu.kanade.tachiyomi.ui.base.activity.BaseActivity
import eu.kanade.tachiyomi.util.system.toast
import eu.kanade.tachiyomi.util.view.setComposeContent
import kotlinx.coroutines.launch
import reikai.data.recovery.DatabaseRecovery
import reikai.util.MainActivityTarget
import reikai.util.runCatchingCancellable
import tachiyomi.i18n.MR

class CrashActivity : BaseActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        WindowCompat.setDecorFitsSystemWindows(window, false)

        val exception = GlobalExceptionHandler.getThrowableFromIntent(intent)
        // RK --> The error handler is a separate process. Only the main app can restore a copy.
        var reviewId by mutableStateOf<String?>(null)
        var restarting = false
        lifecycleScope.launch {
            reviewId = runCatchingCancellable { DatabaseRecovery.get(this@CrashActivity).crashReviewId() }.getOrNull()
        }
        fun restart(review: String?) {
            if (restarting) return
            restarting = true
            lifecycleScope.launch {
                if (review != null) {
                    val request = runCatchingCancellable {
                        DatabaseRecovery.get(this@CrashActivity).reviewOnRestart(review)
                    }
                    if (request.isFailure) {
                        restarting = false
                        reviewId = null
                        toast(MR.strings.recovery_failure)
                        return@launch
                    }
                }
                finishAffinity()
                startActivity(Intent(this@CrashActivity, MainActivityTarget::class.java))
            }
        }
        // RK <--
        setComposeContent {
            CrashScreen(
                exception = exception,
                onReviewClick = reviewId?.let { id -> { restart(id) } }, // RK
                onRestartClick = { restart(null) }, // RK
            )
        }
    }
}
