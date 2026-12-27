package reikai.presentation.reader

import android.content.Context
import android.net.Uri
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import coil3.fetch.SourceFetchResult
import eu.kanade.tachiyomi.network.HttpException
import eu.kanade.tachiyomi.util.system.openInBrowser
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import logcat.LogPriority
import okio.BufferedSource
import reikai.data.coil.NovelImage
import reikai.novel.content.NovelChapterAddress
import reikai.presentation.reader.web.NovelWebFonts
import reikai.presentation.reader.web.NovelWebImages
import reikai.presentation.webview.closeOnRendererGone
import tachiyomi.core.common.util.system.logcat
import java.io.ByteArrayInputStream

/**
 * Keeps a chapter document on the page it was loaded as.
 *
 * The reader WebView carries the native bridge and the app's shared cookie jar, so a foreign page
 * loaded into it inherits both. Tapped web links go to the host and in-chapter anchors stay on the page.
 * It also serves the chapter's pictures, which
 * [NovelWebImages] routes here.
 */
class NovelChapterNavigationClient(
    private val context: Context,
    /** The document's own URL, as handed to `loadDataWithBaseURL`. */
    private val baseUrl: () -> String?,
    /** The pictures this document's chapters were routed through. */
    private val images: NovelWebImages,
    /** The reading font, served from an address this viewport handed out. */
    private val fonts: NovelWebFonts,
    /** A supervisor scope the reader cancels on close, which cancels a fetch still in flight and closes a
     *  picture the WebView is still reading, rather than leaving its thread on it until the network times out. */
    private val scope: CoroutineScope,
    /** Closes the reader once the renderer died; the WebView takes nothing but destroy() from here on. */
    private val onRendererGone: () -> Unit,
    private val onWebLink: ((String) -> Unit)? = null,
    /** The picture, and whether it is a Retry, which reads past the cache. */
    private val fetchImage: suspend (NovelImage, fresh: Boolean) -> SourceFetchResult,
) : WebViewClient() {

    override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean =
        context.closeOnRendererGone(detail, onRendererGone)

    /** Called on a WebView worker thread, which is why it may block. A failure is an error status, which
     *  the page draws as a failed picture with Retry. */
    override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
        fonts.response(context, request.url.toString())?.let { return it }
        val image = images.imageFor(request.url.toString()) ?: return null
        val fresh = images.isRetry(request.url.toString())
        return try {
            // Streamed rather than copied, so a picture is never whole in the heap; the stream is bound to the
            // scope, so closing the reader stops a transfer the WebView is still reading.
            val (type, body) = runBlocking {
                scope.async(Dispatchers.IO) {
                    val result = fetchImage(image, fresh)
                    val body = ScopedImageStream(result.source, scope.coroutineContext.job)
                    try {
                        body.read { imageResponseType(result.mimeType, it) } to body
                    } catch (e: Throwable) {
                        body.close()
                        throw e
                    }
                }.await()
            }
            WebResourceResponse(type, null, body)
        } catch (e: Exception) {
            logcat(LogPriority.DEBUG) { "Failed to load a chapter image: ${e.javaClass.simpleName}" }
            // Only an error status is accepted here; a redirect or an unknown code throws.
            val code = (e as? HttpException)?.code?.takeIf { it in 400..599 } ?: 502
            WebResourceResponse(null, null, code, "Image unavailable", emptyMap(), ByteArrayInputStream(ByteArray(0)))
        }
    }

    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
        return when (decide(request.url.toString(), baseUrl(), request.hasGesture())) {
            Decision.ALLOW -> false
            Decision.BLOCK -> true
            Decision.OPEN_EXTERNALLY -> {
                val url = request.url.toString()
                onWebLink?.invoke(url) ?: context.openInBrowser(Uri.parse(url))
                true
            }
        }
    }

    enum class Decision { ALLOW, BLOCK, OPEN_EXTERNALLY }

    companion object {

        /**
         * `loadDataWithBaseURL` makes [baseUrl] the document's own URL, so a link to it plus a fragment
         * is the chapter jumping within itself. The URL alone is not: a link to it (an empty `href`
         * resolves there) loads the live page from the source's site, bridge and cookies included. A
         * null base means the document has no origin worth trusting, and then nothing is same-document.
         */
        fun decide(requestUrl: String, baseUrl: String?, hasGesture: Boolean): Decision {
            if (NovelChapterAddress.fragmentInDocument(requestUrl, baseUrl) != null) return Decision.ALLOW
            if (requestUrl == baseUrl) return Decision.BLOCK
            val isWeb = NovelChapterAddress.isWebAddress(requestUrl)
            // Without a gesture the page is navigating itself, which a chapter has no reason to do.
            return if (hasGesture && isWeb) Decision.OPEN_EXTERNALLY else Decision.BLOCK
        }
    }
}

/**
 * The type a picture is served under. The disk cache keeps none, and Chromium sniffs a raster format but
 * never SVG, which it draws only when named so: a cached SVG served untyped failed on every open after the first.
 */
internal fun imageResponseType(mimeType: String?, body: BufferedSource): String {
    if (mimeType != null) return mimeType
    // Peeked, so the whole picture is still there to stream.
    val peek = body.peek()
    peek.request(SNIFF_BYTES)
    val head = peek.buffer.readUtf8(minOf(peek.buffer.size, SNIFF_BYTES)).trimStart('\uFEFF', ' ', '\n', '\r', '\t')
    return if (head.startsWith("<svg") || (head.startsWith("<?xml") && "<svg" in head)) "image/svg+xml" else "image/*"
}

private const val SNIFF_BYTES = 512L
