package eu.kanade.tachiyomi.ui.setting.track

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.webkit.CookieManager
import android.widget.Toast
import androidx.lifecycle.lifecycleScope
import eu.kanade.presentation.webview.TrackerLoginWebViewScreen
import eu.kanade.tachiyomi.data.track.CookieLoginTracker
import eu.kanade.tachiyomi.data.track.Tracker
import eu.kanade.tachiyomi.ui.base.activity.BaseActivity
import eu.kanade.tachiyomi.util.system.WebViewUtil
import eu.kanade.tachiyomi.util.system.isOnline
import eu.kanade.tachiyomi.util.system.toast
import eu.kanade.tachiyomi.util.view.setComposeContent
import kotlinx.coroutines.launch
import mihon.app.di.appGraph
import reikai.data.recovery.RecoveryStartup
import reikai.presentation.track.TrackerError
import reikai.presentation.track.trackerErrorMessage
import reikai.util.runCatchingCancellable
import tachiyomi.core.common.util.system.logcat
import tachiyomi.i18n.MR

/**
 * Signs into a [CookieLoginTracker] by showing the service's own login page and watching for the
 * session cookie it sets. The tracker owns the extraction, so this screen never learns what any
 * particular service's cookies look like.
 *
 * Nothing is returned to the caller: the credential is saved here and every tracker row already
 * renders from `isLoggedInFlow`, so the settings screen updates on its own.
 */
class TrackerWebViewLoginActivity : BaseActivity() {

    private var captured = false

    override fun onCreate(savedInstanceState: Bundle?) {
        if (!RecoveryStartup.isReady) {
            super.onCreate(null)
            RecoveryStartup.redirect(this)
            finish()
            return
        }
        super.onCreate(savedInstanceState)

        if (!WebViewUtil.supportsWebView(this)) {
            toast(MR.strings.information_webview_required, Toast.LENGTH_LONG)
            finish()
            return
        }

        val tracker = appGraph.trackerManager.get(intent.getLongExtra(TRACKER_ID, -1L))
        val cookieLogin = tracker as? CookieLoginTracker
        if (tracker == null || cookieLogin == null) {
            finish()
            return
        }

        val defaultUserAgentProvider = appGraph.networkHelper::defaultUserAgentProvider
        setComposeContent {
            TrackerLoginWebViewScreen(
                title = stringResourceLoginTitle(tracker),
                url = cookieLogin.cookieLoginUrl,
                defaultUserAgentProvider = defaultUserAgentProvider,
                onUp = { finish() },
                onPageFinished = { tryCapture(tracker, cookieLogin, explicit = false) },
                onConfirmLogin = { tryCapture(tracker, cookieLogin, explicit = true) },
            )
        }
    }

    /**
     * Called after each page load and again when the user taps the check.
     *
     * [explicit] separates the two: an automatic attempt that finds nothing is simply a page the
     * user has not signed in on yet, while a tap that finds nothing is a question that deserves an
     * answer. tsundoku's equivalent stays silent either way, so a mistimed tap looks like a dead
     * button.
     */
    private fun tryCapture(tracker: Tracker, cookieLogin: CookieLoginTracker, explicit: Boolean) {
        if (captured) return
        val cookies = CookieManager.getInstance().getCookie(cookieLogin.cookieDomain)
        val credential = cookies?.let(cookieLogin::credentialFromCookies)
        if (credential == null) {
            if (explicit) toast(MR.strings.login_webview_not_signed_in)
            return
        }

        captured = true
        lifecycleScope.launch {
            val failure = cookieLoginFailure(tracker, cookieLogin, credential)
            if (failure == null) {
                toast(MR.strings.login_success)
                finish()
            } else {
                toast(failure)
                captured = false
            }
        }
    }

    private fun stringResourceLoginTitle(tracker: Tracker): String =
        getString(MR.strings.login_title.resourceId, tracker.name)

    companion object {
        internal const val TRACKER_ID = "tracker_id"

        fun newIntent(context: Context, trackerId: Long): Intent =
            Intent(context, TrackerWebViewLoginActivity::class.java).apply {
                putExtra(TRACKER_ID, trackerId)
                addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
    }
}

/**
 * Signs [tracker] in with [credential], or says why it failed in the words a failed bind or refresh
 * uses; null when the sign-in took.
 */
internal suspend fun Context.cookieLoginFailure(
    tracker: Tracker,
    cookieLogin: CookieLoginTracker,
    credential: String,
): String? = runCatchingCancellable { cookieLogin.loginWithCookie(credential) }.exceptionOrNull()?.let { e ->
    // The message is the service's, never the credential.
    logcat { "${tracker.name} cookie login failed: ${e.message}" }
    signOutAfterFailedLogin(tracker, e)
    trackerErrorMessage(tracker.name, e)
}

/**
 * Signs [tracker] out after a sign-in failed with [error]. A cookie-login tracker stores nothing until the
 * service accepts it, and its logout clears the site's cookies too, so only a refusal signs it out: a
 * timeout, an offline check or a closed screen says nothing about the session.
 */
internal fun Context.signOutAfterFailedLogin(tracker: Tracker, error: Throwable) {
    if (tracker !is CookieLoginTracker || TrackerError.of(error, isOnline()) == TrackerError.SignedOut) {
        tracker.logout()
    }
}
