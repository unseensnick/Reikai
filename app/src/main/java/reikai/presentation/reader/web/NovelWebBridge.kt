package reikai.presentation.reader.web

import android.webkit.JavascriptInterface

/**
 * What the WebView rendering mode's page can call, as named methods so a chapter id stays one rather
 * than being re-parsed out of JSON. A chapter id crosses as text, since a JS number cannot hold every
 * `Long`. Every method carries the document's token: the object is exposed to every frame, and a
 * chapter's script, a frame it creates, or the page being replaced can call it without holding one.
 */
class NovelWebBridge(
    /** Runs a report's [call] if [documentToken] names the document the host built last and it has
     *  reported ready. Every method arrives on a WebView binder thread, so this is also where a call
     *  reaches the main thread. */
    private val fromDocument: (documentToken: String, call: () -> Unit) -> Unit,
    /** The same for what the reader's own finger does, which needs the token only: a chapter script
     *  holding up the parse holds up the ready report, and the menu has to open meanwhile. */
    private val fromReader: (documentToken: String, call: () -> Unit) -> Unit,
    private val onVisibleChapter: (chapterId: Long) -> Unit,
    private val onProgress: (chapterId: Long, fraction: Double) -> Unit,
    private val onProgressSettled: (chapterId: Long, fraction: Double) -> Unit,
    private val onTopLine: (chapterId: Long, line: Int?) -> Unit,
    private val onRetryBoundary: (forward: Boolean) -> Unit,
    /** A tap on the page, as fractions of its width and height. */
    private val onTap: (x: Float, y: Float) -> Unit,
    private val onStepChapter: (forward: Boolean) -> Unit,
    private val onChapterFits: (chapterId: Long, fits: Boolean) -> Unit,
    private val onChapterEndSeen: (chapterId: Long) -> Unit,
    /** Paged reading: something other than a page being shown moved the column. */
    private val onPagedMoved: () -> Unit,
    /** Paged reading: the pictures of the chapter on screen have landed, so its page is ready to read. */
    private val onPagedPicturesLanded: (chapterId: Long) -> Unit,
    /** The reader asked to see the picture at [src], in chapter [chapterId], full screen (NovelPictureGesture). */
    private val onPictureOpened: (src: String, chapterId: Long?) -> Unit,
    /** A long press on, or a selection of, the translated stretches marked `data-rk-src` [indices], in chapter
     *  [chapterId]. */
    private val onOriginalAsked: (chapterId: Long, indices: List<Int>) -> Unit,
    /** The one call that is not gated: it is what tells the host which token is the page's. */
    private val onReady: (documentToken: String) -> Unit,
) {

    @JavascriptInterface
    fun onVisibleChapter(documentToken: String, chapterId: String) {
        chapterId.toLongOrNull()?.let { fromDocument(documentToken) { onVisibleChapter(it) } }
    }

    @JavascriptInterface
    fun onProgress(documentToken: String, chapterId: String, fraction: Double) {
        chapterId.toLongOrNull()?.let { fromDocument(documentToken) { onProgress(it, fraction) } }
    }

    @JavascriptInterface
    fun onProgressSettled(documentToken: String, chapterId: String, fraction: Double) {
        chapterId.toLongOrNull()?.let { fromDocument(documentToken) { onProgressSettled(it, fraction) } }
    }

    /** [line] is -1 while no chapter is at the top, since a JS null does not cross as an `Int`. */
    @JavascriptInterface
    fun onTopLine(documentToken: String, chapterId: String, line: Int) {
        chapterId.toLongOrNull()?.let { fromDocument(documentToken) { onTopLine(it, line.takeIf { it >= 0 }) } }
    }

    @JavascriptInterface
    fun onRetryBoundary(documentToken: String, forward: Boolean) =
        fromReader(documentToken) { onRetryBoundary.invoke(forward) }

    @JavascriptInterface
    fun onTap(documentToken: String, x: Double, y: Double) =
        fromReader(documentToken) { onTap.invoke(x.toFloat(), y.toFloat()) }

    @JavascriptInterface
    fun onStepChapter(documentToken: String, forward: Boolean) =
        fromReader(documentToken) { onStepChapter.invoke(forward) }

    @JavascriptInterface
    fun onChapterFits(documentToken: String, chapterId: String, fits: Boolean) {
        chapterId.toLongOrNull()?.let { fromDocument(documentToken) { onChapterFits(it, fits) } }
    }

    @JavascriptInterface
    fun onChapterEndSeen(documentToken: String, chapterId: String) {
        chapterId.toLongOrNull()?.let { fromDocument(documentToken) { onChapterEndSeen(it) } }
    }

    @JavascriptInterface
    fun onPagedMoved(documentToken: String) = fromDocument(documentToken) { onPagedMoved.invoke() }

    @JavascriptInterface
    fun onPagedPicturesLanded(documentToken: String, chapterId: String) {
        chapterId.toLongOrNull()?.let { fromDocument(documentToken) { onPagedPicturesLanded(it) } }
    }

    @JavascriptInterface
    fun onPictureOpened(documentToken: String, src: String, chapterId: String) =
        fromReader(documentToken) { onPictureOpened.invoke(src, chapterId.toLongOrNull()) }

    @JavascriptInterface
    fun onOriginalAsked(documentToken: String, indices: String, chapterId: String) {
        val id = chapterId.toLongOrNull() ?: return
        // Comma-separated, a selection naming each stretch it touches
        val at = indices.split(',').mapNotNull { it.trim().toIntOrNull() }.ifEmpty { return }
        fromReader(documentToken) { onOriginalAsked.invoke(id, at) }
    }

    @JavascriptInterface
    fun onReady(documentToken: String) = onReady.invoke(documentToken)

    companion object {
        /** The name the page reaches this by, matching `reader.js`. */
        const val NAME = "ReikaiWeb"
    }
}
