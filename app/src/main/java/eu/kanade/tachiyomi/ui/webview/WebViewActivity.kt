package eu.kanade.tachiyomi.ui.webview

import android.app.assist.AssistContent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.compose.runtime.CompositionLocalProvider
import androidx.core.net.toUri
import eu.kanade.tachiyomi.R
import eu.kanade.tachiyomi.ui.base.activity.BaseActivity
import eu.kanade.tachiyomi.util.view.setComposeContent
import kotlinx.serialization.json.Json
import mihon.core.navigation.LocalAssistUrl
import mihon.core.navigation.WebViewRoute
import reikai.data.recovery.RecoveryStartup
import reikai.navigation.NovelWebTarget

class WebViewActivity : BaseActivity() {

    private var assistUrl: String? = null

    init {
        registerSecureActivity(this)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        // RK -->
        if (!RecoveryStartup.isReady) {
            super.onCreate(null)
            RecoveryStartup.redirect(this)
            finish()
            return
        }
        // RK <--
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(
                OVERRIDE_TRANSITION_OPEN,
                R.anim.shared_axis_x_push_enter,
                R.anim.shared_axis_x_push_exit,
            )
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(R.anim.shared_axis_x_push_enter, R.anim.shared_axis_x_push_exit)
        }
        super.onCreate(savedInstanceState)

        val route = intent.getStringExtra(ROUTE_KEY)?.let { Json.decodeFromString<WebViewRoute>(it) } ?: return

        setComposeContent {
            CompositionLocalProvider(LocalAssistUrl provides { assistUrl = it }) {
                WebViewScreen(route, onNavigateUp = ::finish)
            }
        }
    }

    override fun onProvideAssistContent(outContent: AssistContent) {
        super.onProvideAssistContent(outContent)
        assistUrl?.let { outContent.webUri = it.toUri() }
    }

    override fun finish() {
        super.finish()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(
                OVERRIDE_TRANSITION_CLOSE,
                R.anim.shared_axis_x_pop_enter,
                R.anim.shared_axis_x_pop_exit,
            )
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(R.anim.shared_axis_x_pop_enter, R.anim.shared_axis_x_pop_exit)
        }
    }

    companion object {
        internal const val ROUTE_KEY = "route_key" // RK

        // RK -->

        /**
         * A novel chapter's page, sent with its source's headers and offering to save the chapter's text
         * from it where its source can.
         */
        fun newNovelChapterIntent(
            context: Context,
            url: String,
            title: String?,
            novelId: Long,
            chapterId: Long,
            novelSourceId: String?,
        ): Intent = newIntent(
            context,
            WebViewRoute(
                url = url,
                initialTitle = title,
                novel = novelSourceId?.let { NovelWebTarget.Page(it, novelId, chapterId) } ?: NovelWebTarget.None,
            ),
        )
        // RK <--

        fun newIntent(context: Context, url: String, sourceId: Long? = null, title: String? = null): Intent =
            newIntent(context, WebViewRoute(url, title, sourceId)) // RK: one route builder for both kinds

        // RK
        private fun newIntent(context: Context, route: WebViewRoute): Intent {
            return Intent(context, WebViewActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)
                putExtra(ROUTE_KEY, Json.encodeToString(route))
            }
        }
    }
}
