package reikai.novel.network

import android.content.Context
import android.webkit.WebSettings

/**
 * The request headers a light-novel network call carries when the caller, not a plugin, builds the
 * request, for a plugin's own fetches ([reikai.novel.host.LnHostBridge]) and its images
 * ([NovelImageRequests]). Mihon's shared network client otherwise injects a stripped, generic
 * "Android 10; K" User-Agent, which some LN hosts answer with a degraded page or a thumbnail-only
 * cover; LNReader sends the device's WebView UA, as here but for one tag. Cookies ride the shared OkHttp
 * `cookieJar`, the same jar FlareSolverr populates, and need no handling here.
 */

@Volatile
private var cachedDeviceUserAgent: String? = null

/**
 * The device WebView User-Agent (real model + Android + Chrome version) without its `; wv` tag, cached per
 * process once known; an empty string when the lookup fails, which callers read as "keep the client default"
 * and which is asked again next time, since a WebView mid-update fails a lookup it later answers.
 */
fun deviceWebViewUserAgent(context: Context): String {
    cachedDeviceUserAgent?.let { return it }
    val agent = runCatching { WebSettings.getDefaultUserAgent(context) }.getOrNull()
    return agent?.takeIf { it.isNotBlank() }?.let(::withoutWebViewTag)?.also { cachedDeviceUserAgent = it }.orEmpty()
}

// Some firewalls block the tag outright, with no check to pass. `Version/4.0` stays, since another site refuses an
// agent without it (docs/dev/subsystems/ln-plugin-host.md).
private fun withoutWebViewTag(agent: String): String = agent.replace("; wv)", ")")
