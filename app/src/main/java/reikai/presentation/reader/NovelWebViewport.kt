package reikai.presentation.reader

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.widget.FrameLayout
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.core.view.ViewCompat
import coil3.imageLoader
import eu.kanade.tachiyomi.ui.reader.viewer.ViewerNavigation
import eu.kanade.tachiyomi.util.system.setDefaultSettings
import eu.kanade.tachiyomi.util.system.toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import mihon.app.di.appGraph
import org.json.JSONArray
import org.json.JSONObject
import reikai.data.coil.fetchNovelImage
import reikai.domain.novel.NovelPageLayout
import reikai.domain.novel.NovelRenderingMode
import reikai.domain.reader.ChapterProgress
import reikai.domain.reader.fraction
import reikai.novel.content.NovelChapterAddress
import reikai.novel.content.NovelCodeSnippet
import reikai.novel.font.NovelFontManager
import reikai.novel.network.NovelImageRequests
import reikai.novel.source.NovelChapterStylesheet
import reikai.presentation.reader.text.CHAPTER_IMAGE_WAIT_MS
import reikai.presentation.reader.text.NovelSeam
import reikai.presentation.reader.text.ResumeVeil
import reikai.presentation.reader.web.ChapterWebView
import reikai.presentation.reader.web.NovelDocumentGate
import reikai.presentation.reader.web.NovelWebBridge
import reikai.presentation.reader.web.NovelWebDocument
import reikai.presentation.reader.web.NovelWebFonts
import reikai.presentation.reader.web.NovelWebImages
import reikai.presentation.reader.web.NovelWebSnippets
import reikai.util.applyWebContentsDebugging
import tachiyomi.core.common.i18n.pluralStringResource
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.preference.Preference
import tachiyomi.i18n.MR
import kotlin.coroutines.resume
import kotlin.math.abs

/**
 * The light-novel adapter under [ReaderViewport], rendering chapters into a document that is
 * Reikai's own: its stylesheet and engine come from `assets/novel-web/`, not the vendored bundle.
 *
 * The volume-key preferences arrive as values rather than a preferences class: the switch is read on each
 * press, and the direction and distance come from the last settings push. Building a chapter's page reads
 * the app graph's UI preferences for its chrome colours, so the context has to be the app's.
 */
@SuppressLint("SetJavaScriptEnabled")
class NovelWebViewport(
    private val context: Context,
    /** The user's added fonts, which the page embeds when one is chosen. */
    private val fontManager: NovelFontManager,
    /** Each picture's fetch with its source's client and headers, the text renderer's own. */
    private val imageRequests: NovelImageRequests,
    /** Long press selects text, the same setting the native viewport reads. Links keep working here,
     *  which the native one cannot offer alongside selection. */
    private val textSelectable: Boolean,
    /** Scrolling, or the same column a page at a time ([NovelPaging]). A change rebuilds the viewport. */
    private val pageLayout: NovelPageLayout,
    private val callbacks: NovelViewportCallbacks,
    /** Two settings only a WebView renderer can honour, so the rows are gated to this mode. A change to
     *  either rebuilds the viewport (`NovelReaderProvider.viewportRebuilds`). */
    private val useOriginalFonts: Boolean,
    private val sourceCssPriority: Boolean,
    /** Chrome's inspector and a toast per script error, for the user's own snippets and a source's scripts.
     *  The inspector is process-wide, so building a viewport with this off closes it for every WebView. */
    private val devTools: Boolean = false,
    /** Auto-scroll's speed, which the engine runs this at while it is on. */
    autoScrollSpeed: Preference<Float>,
    /** Seconds per page while auto-scroll turns pages instead. */
    autoScrollInterval: Preference<Int>,
    /** Two pages side by side when paged ([NovelSpreads]). A change rebuilds the viewport. */
    spread: Boolean = false,
) : ReaderViewport, TextViewport, ChapterWindow {

    private val paged = pageLayout.isPaged

    /** Each chapter's pages as last measured, kept while its item and the page keep their heights. */
    private val measuredPages = mutableMapOf<Long, MeasuredPages>()

    /** [textTop] and [scrollable] place the chapter's text in its item, which a page's share is measured on. */
    private class MeasuredPages(
        val height: Double,
        val contentHeight: Double,
        val pages: List<NovelPaging.Page>,
        val textTop: Float,
        val scrollable: Float,
    )

    /** One turn, seek or snap at a time, each reading where the last one left the page. */
    private val paging = Mutex()

    /** A snap the page asked for that has not started yet, so a burst of asks runs one. */
    private var snapQueued = false

    /** A saved share the opening document lands on once it is up, since only this side knows its pages. */
    private var openingShare: ChapterProgress.Percent? = null

    /** The page a stepped auto-scroll counts on, changed whenever another page shows. */
    private val shownPage = MutableStateFlow(ShownPage(Unit, ready = false))

    /** The chapter the reader is actually in, which the rail seeks inside of. */
    private var visibleChapterId: Long? = null

    /** The document URL the chapter was loaded as, so the navigation policy can tell a footnote jump
     *  from the chapter trying to leave. */
    private var loadedBaseUrl: String? = null

    /** Above the WebView, whose client is built with it. */
    private val webImages = NovelWebImages()

    /** The last auto-scroll speed the engine asked for, 0 when stopped, so a new document can be given it. */
    private var autoScrollPixelsPerFrame = 0f

    /** What the chrome covers from each edge in CSS pixels, held for the same reason. */
    private var obscuredTop = 0f
    private var obscuredBottom = 0f

    /**
     * Window verbs the page was not up to receive yet. Loading a document is asynchronous, so the
     * host's first append and prepend arrive while the page is still an empty frame, where the call
     * would find no engine and be dropped without a trace. Held in order and flushed on ready.
     */
    private val pendingWindowVerbs = mutableListOf<PendingCall>()

    /** A call held for the page, with where its result goes when the caller wants one. */
    private class PendingCall(val js: String, val onResult: ((String?) -> Unit)?)

    /**
     * Every call still owed a result, held or already handed to the page. A page replaced or destroyed
     * never answers what it was handed, so these are answered null then, and a result that still
     * arrives afterwards finds its call gone.
     */
    private val awaitingResult = mutableSetOf<PendingCall>()

    /** Which document the host hears, and whether it has reported ready. A stale ready opening it sent
     *  the new document's verbs to a page that dropped them. */
    private val gate = NovelDocumentGate()

    /**
     * The chapters the open document holds, in reading order, as the verbs sent to it leave them. A
     * seam names the chapter either side of it, and one of the two is always the chapter already there,
     * so its marker is worked out here from what was sent rather than read back off the page.
     */
    private val held = mutableListOf<NovelReaderViewModel.LoadedChapter>()

    /** What each edge of the open document shows. A window change that leaves an edge alone must not
     *  redraw it, or the Retry the reader just tapped comes back while that retry is still running. */
    private var shownPrevious: NovelReaderViewModel.BoundaryFailure? = null
    private var shownNext: NovelReaderViewModel.BoundaryFailure? = null

    /** The end marker the open document shows, so a window change that keeps it sends nothing. */
    private var shownEnd: NovelSeam? = null

    /** What the open document's variables were last written from, so an inset that changes after the
     *  build can be written again. A document rebuilt before its window attached reads an inset of 0. */
    private var documentSettings: NovelReaderSettings? = null
    private var documentInset = 0

    // Bridge messages arrive on a WebView background thread, so UI-affecting callbacks marshal here.
    private val mainHandler = Handler(Looper.getMainLooper())

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val webFonts = NovelWebFonts()

    /** The source stylesheets the document holds, so a merged series adds each source's once. */
    private val sourceStylesheets = mutableSetOf<NovelChapterStylesheet>()

    /** The family the page holds a face for, so a settings push knows when the face has to change. */
    private var faceFamily: String? = null
    private var faceJob: Job? = null

    private var fingerDown = false

    /**
     * Over the WebView while a document opens, in the page colour. A view of its own above it rather than the
     * WebView's foreground: the page's frames draw over the WebView's own foreground once it paints, which
     * showed every landing and snap the veil was meant to hide. Passes touches on; the WebView holds them.
     */
    private val veilView = View(context).apply { visibility = View.GONE }

    /** Up from a document opening on a saved percent until it reports ready, which the page holds until that
     *  percent has landed on its pictures. Declared above the WebView that reads it. */
    private val resumeVeil: ResumeVeil = ResumeVeil { up ->
        documentSettings?.let { veilView.setBackgroundColor(readerBackgroundColorInt(it.backgroundColor)) }
        veilView.visibility = if (up) View.VISIBLE else View.GONE
    }

    /** Whether the touch on screen went down under the veil, which keeps all of it from the page. */
    private var touchHeld = false

    /** Set when the renderer dies, after which the WebView takes nothing but destroy(). */
    private var rendererGone = false

    internal val webView = ChapterWebView(context, callbacks).apply {
        setDefaultSettings()
        context.applyWebContentsDebugging(devTools)
        if (devTools) {
            webChromeClient = object : WebChromeClient() {
                override fun onConsoleMessage(message: ConsoleMessage): Boolean {
                    if (message.messageLevel() == ConsoleMessage.MessageLevel.ERROR) {
                        context.toast(message.message().take(CONSOLE_TOAST_CHARS))
                    }
                    // Not consumed, so the message still reaches logcat and the inspector's console.
                    return false
                }
            }
        }
        webViewClient = NovelChapterNavigationClient(
            context,
            { loadedBaseUrl },
            webImages,
            webFonts,
            scope,
            onRendererGone = ::closeReader,
            onWebLink = callbacks.onWebLink,
        ) { image, fresh ->
            // The text renderer's fetch and cache, so switching modes downloads nothing again. A Retry reads
            // past the cache, as the text renderer's does, since the bytes that failed may be what it holds.
            fetchNovelImage(
                image,
                imageRequests,
                context.imageLoader.diskCache,
                readCache = !fresh,
                writeCache = true,
                owner = scope.coroutineContext.job,
            )
        }
        // The stylesheet and engine are inlined into the document, so this mode needs no file origin at
        // all and the flag stays off.
        settings.allowFileAccess = false
        isLongClickable = textSelectable
        // A page has no place in a scroll to show, and the WebView draws its scrollbar itself, not the page.
        isVerticalScrollBarEnabled = !paged
        if (textSelectable) {
            isFocusable = true
            isFocusableInTouchMode = true
        }
        addJavascriptInterface(
            NovelWebBridge(
                // All on one thread, so a live progress report still queued cannot land after a settled one.
                fromDocument = { token, call -> mainHandler.post { if (gate.admitsReport(token)) call() } },
                fromReader = { token, call -> mainHandler.post { if (gate.admitsReaderCall(token)) call() } },
                onVisibleChapter = { id ->
                    visibleChapterId = id
                    callbacks.onVisibleChapter(id)
                },
                onProgress = { id, f -> callbacks.onProgressChanged(id, ChapterProgress.Percent.of(f)) },
                onProgressSettled = { id, f -> callbacks.onProgressSettled(id, ChapterProgress.Percent.of(f)) },
                onTopLine = callbacks.onTopLine,
                onRetryBoundary = callbacks.onRetryBoundary,
                onTap = ::onPageTap,
                // Paged, the swipe turns a page the way the pages lie, as a pager's does.
                onStepChapter = { forward ->
                    if (paged) turnPage(forward = forward != pageLayout.isRtl) else callbacks.onStepChapter(forward)
                },
                onChapterFits = callbacks.onChapterFits,
                onChapterEndSeen = callbacks.onChapterEndSeen,
                onPagedMoved = ::requestSnap,
                onPagedPicturesLanded = { id ->
                    shownPage.update { if ((it.key as? Pair<*, *>)?.first == id) it.copy(ready = true) else it }
                    if (endWaitingOnPictures == id) reportEnd(id)
                },
                // Only an address this viewport routed, or inline data, so the page names nothing else to load.
                onPictureOpened = { src, chapterId ->
                    (webImages.imageFor(src) ?: src.takeIf(NovelChapterAddress::isDataAddress))?.let { model ->
                        callbacks.onPictureOpened(model, held.firstOrNull { it.chapterId == chapterId }?.title)
                    }
                },
                onOriginalAsked = callbacks.onOriginalAsked,
                // Auto-scroll is a call into the document, so one that was not up yet dropped it.
                onReady = { token -> mainHandler.post { onPageReady(token) } },
            ),
            NovelWebBridge.NAME,
        )
        // A scroll made while a finger is down is the reader's, as is the fling after it: the page's own seek,
        // keys, read aloud and auto-scroll move the window too. Not consumed, so selection and the page's touches
        // still run, except under the veil, where a scroll would cancel the landing the veil is waiting on.
        setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    fingerDown = true
                    touchHeld = resumeVeil.isUp
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> fingerDown = false
            }
            touchHeld
        }
        setOnGenericMotionListener { _, event ->
            if (novelWheelScrolls(event, paged, veiled = resumeVeil.isUp)) callbacks.onReaderTurned()
            resumeVeil.isUp
        }
        setOnScrollChangeListener { _, _, y, _, oldY ->
            if (fingerDown && y != oldY) callbacks.onReaderTurned()
            if (autoScrollPixelsPerFrame != 0f && !resumeVeil.isUp && y != oldY) callbacks.onAutoScrolled()
            callbacks.onScrolled(y - oldY, fingerDown)
            viewScrollCaughtUp()
        }
    }

    /** Whether the veil is over the page. */
    internal val isVeiled: Boolean get() = veilView.visibility == View.VISIBLE

    /** The WebView with the veil stacked over it, which is what the reader holds on one page at a time. */
    private val frame: View = FrameLayout(context).apply {
        addView(
            webView,
            ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
        )
        addView(
            veilView,
            ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
        )
        // The reader's container blocks descendant focus, which this lifts for the view it holds.
        if (textSelectable) addOnAttachStateChangeListener(SelectableWhileAttached())
        // Every layout of the view the reader lays out, because the inset is only known once the window has one
        // and it moves with the system bars; comparing first keeps an unchanged one from rewriting the page.
        addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> refreshTopInset() }
        // A 180 degree flip moves the cutout with no layout at all.
        ViewCompat.setOnApplyWindowInsetsListener(this) { view, insets ->
            refreshTopInset()
            ViewCompat.onApplyWindowInsets(view, insets)
        }
    }

    /** The two-page host the frame is drawn in, null for one page at a time. The frame is two pages tall. */
    private val spreadHost: NovelSpreadHost? = if (paged && spread) {
        // The spread draws the frame twice. A WebView draws through a render-thread functor, which a Vulkan
        // driver crashed in once with it drawn twice a frame; on a layer it draws once and the layer twice.
        frame.setLayerType(View.LAYER_TYPE_HARDWARE, null)
        NovelSpreadHost(context, frame, heightFactor = 2, rtl = pageLayout.isRtl) {
            documentSettings?.let { readerBackgroundColorInt(it.backgroundColor) } ?: 0
        }
    } else {
        null
    }

    override val view: View = spreadHost ?: frame

    override val renderingMode: NovelRenderingMode get() = NovelRenderingMode.WEBVIEW

    // Below [view], which it slides: a property declared above another is built before it.
    private val slide = PageSlide(view)

    override val isRtl: Boolean
        get() = pageLayout.isRtl

    /**
     * Seeks inside the chapter being read rather than across the document, because with a window the
     * two stopped being the same thing: a rail at half way means half of this chapter, not half of
     * everything loaded around it. A page index, the paged slider's unit, is honoured only while paged;
     * paged, a percent lands on the page holding that share of the scroll, as a reopen does. Queued
     * like a window verb: the engine runs ahead of the chapter, so a seek while a long one still parses
     * measured half a page, and could count the chapter's end as seen, which is reported only once.
     */
    override fun seekTo(progress: ChapterProgress) {
        if (progress is ChapterProgress.Pages && !paged) return
        if (paged) {
            scope.launch {
                paging.withLock { seekPage(progress, where(cancelResume = true) ?: return@withLock) }
            }
            return
        }
        val chapterId = visibleChapterId ?: return
        runOrQueue("rkReader.seekWithin(${JSONObject.quote(chapterId.toString())}, ${progress.fraction});")
    }

    // Nothing to do: a step reloads the document, which starts at that chapter's own stored position.
    override fun onChapterStepped() = Unit

    override fun destroy() {
        // Its copy sits in the host's container, which outlives this viewport.
        slide.finish()
        // First: a caller dropPendingCalls resumes can queue again, and a closed gate parks it.
        gate.close()
        dropPendingCalls()
        scope.cancel()
        if (!rendererGone) {
            webView.stopLoading()
            // The bridge captures the host and is called off the main thread, so drop it before teardown.
            webView.removeJavascriptInterface(NovelWebBridge.NAME)
        }
        // destroy() on an attached WebView is undefined and pins the hierarchy, hence the detach.
        (webView.parent as? ViewGroup)?.removeView(webView)
        webView.destroy()
    }

    /** A dead renderer closes the reader, as the in-app browser closes its page. */
    private fun closeReader() {
        rendererGone = true
        (context as? Activity)?.finish()
    }

    override fun handleKeyEvent(event: KeyEvent): Boolean = NovelVolumeKeys.handleKey(
        event,
        pageLayout.isRtl,
        held = resumeVeil.isUp,
        active = callbacks.volumeKeysActive,
        settings = documentSettings,
        perform = ::perform,
    ) { fraction -> if (paged) turnPage(forward = fraction > 0) else scrollByFraction(fraction) }

    override fun keyDirection(event: KeyEvent): Int =
        NovelVolumeKeys.keyDirection(
            event,
            pageLayout.isRtl,
            resumeVeil.isUp,
            callbacks.volumeKeysActive,
            documentSettings,
        )

    @Composable
    override fun Content(modifier: Modifier) = ViewportHost(view, modifier)

    override fun handleGenericMotionEvent(event: MotionEvent): Boolean {
        turnPage(forward = novelWheelTurn(event, paged, veiled = resumeVeil.isUp) ?: return false)
        return true
    }

    /**
     * The document is assembled here rather than by the host, because it is this renderer's own
     * format: the cutout inset is a custom property only this document has, and the build itself is
     * off the main thread because a downloaded chapter has its images inlined and the string runs to
     * megabytes.
     */
    override suspend fun load(chapter: NovelReaderViewModel.LoadedChapter, settings: NovelReaderSettings) {
        // The column's own settings in a spread, under the same name so no use below can take the reader's.
        @Suppress("NAME_SHADOWING")
        val settings = spreadHost?.columnSettings(settings) ?: settings
        visibleChapterId = chapter.chapterId
        // A new document reports afresh, as the page's own endsSeen does.
        reportedEnds.clear()
        endWaitingOnPictures = null
        // A new document has no engine until it says so, and whatever the old one had queued belongs
        // to a window that is being replaced. The gate first, as in destroy: a caller dropPendingCalls
        // resumes can ask again at once, and an open gate would send that to the outgoing page.
        val token = gate.open()
        dropPendingCalls()
        held.clear()
        held += chapter
        shownPrevious = null
        shownNext = null
        shownEnd = null
        // A new page has run none of them.
        snippetsRan.clear()
        sourceStylesheets.clear()
        chapter.sourceStylesheet?.let { sourceStylesheets += it }
        // The document is built with this family's face, and any swap still resolving is for the old page.
        faceJob?.cancel()
        faceFamily = settings.fontFamily
        val inset = callbacks.cutoutTopDp()
        documentSettings = settings
        documentInset = inset
        measuredPages.clear()
        shownPage.value = ShownPage(Unit, ready = false)
        opening = if (paged) Opening() else null
        // A line lands on its page wherever the page stops; a share has to name a page, which the page cannot.
        openingShare = chapter.progress.takeIf { paged && chapter.topLine == null && it.hasStarted }
        // Resolving a user font copies it out of the user's storage folder on first use, which is
        // disk work over SAF, so it happens off the main thread with the document build rather than
        // in front of it.
        val fontSource = webFonts.url(fontManager, settings.fontFamily)
        val initialFraction = chapter.progress.fraction
        val safeBaseUrl = NovelChapterAddress.trustedBase(chapter.baseUrl)
        val html = withContext(Dispatchers.Default) {
            NovelWebDocument.build(
                context = context,
                uiPreferences = context.appGraph.uiPreferences,
                chapterId = chapter.chapterId,
                documentToken = token,
                chapterHtml = webImages.rewrite(chapter.html, chapter.baseUrl, chapter.sourceId),
                // Carried into the document rather than scrolled to afterwards, because the page has
                // to exist before it has anywhere to scroll and the load is asynchronous.
                initialFraction = initialFraction,
                // Paged, a chapter not started opens on its first line: held there, it stays on the text when
                // the chapter before joins and brings the seam above, where the column's top would read the seam.
                initialLine = chapter.topLine ?: 0.takeIf { paged && !chapter.progress.hasStarted },
                settings = settings,
                statusBarHeightPx = inset,
                fontSource = fontSource,
                useOriginalFonts = useOriginalFonts,
                sourceCssPriority = sourceCssPriority,
                textSelectable = textSelectable,
                paged = paged,
                spread = spreadHost != null,
                sourceStylesheet = chapter.sourceStylesheet?.css,
                baseUrl = safeBaseUrl,
            )
        }
        loadedBaseUrl = safeBaseUrl
        // Paged, also until the first page is shown: the column lands by scrolling and is masked and moved
        // onto a page frames later, so its opening frames would show between them.
        raiseVeil(paged || ResumeVeil.pageWaits(initialFraction))
        webView.loadDataWithBaseURL(safeBaseUrl, html, "text/html", "UTF-8", null)
        syncEnd()
    }

    // Rewrites the page's variables when the cutout inset moved after the build, which they carry.
    private fun refreshTopInset() {
        val settings = documentSettings
        // The column's settings already, which a spread must not turn into the column's again.
        if (settings != null && callbacks.cutoutTopDp() != documentInset) writeSettings(settings)
    }

    /**
     * Pushes changed display settings into the live document, so a size or colour change reflows in
     * place rather than waiting for the next chapter. The custom properties are rewritten wholesale,
     * since the stylesheet reads them; only what CSS cannot express goes to the page's own settings
     * object. Queued like a window verb, because a change made while a document is still loading
     * would otherwise find no engine and be dropped with no trace until the next chapter.
     */
    override fun applySettings(settings: NovelReaderSettings) {
        writeSettings(spreadHost?.columnSettings(settings) ?: settings)
    }

    private fun writeSettings(settings: NovelReaderSettings) {
        val previous = documentSettings
        val seamsMoved = documentSettings?.alwaysShowChapterTransition != settings.alwaysShowChapterTransition
        documentSettings = settings
        documentInset = callbacks.cutoutTopDp()
        val variables = NovelWebDocument.variables(settings, documentInset)
        val behaviour = NovelWebDocument.behaviourJson(settings).toString()
        // A block, since runOrQueue's guard would otherwise cover only the first of the two.
        runOrQueue(
            "{ document.documentElement.setAttribute('style', ${JSONObject.quote(variables)}); " +
                "rkReader.setSettings($behaviour); }",
        )
        if (settings.fontFamily != faceFamily) swapFontFace(settings.fontFamily)
        if (seamsMoved) redrawSeams()
        if (settings.webSnippets.css != previous?.webSnippets?.css) {
            runOrQueue("rkReader.setSnippetCss(${NovelWebSnippets.jsLiteral(settings.webSnippets.css)});")
        }
        // Before the page is up, the ready report runs them all; after, only an added or edited one.
        if (gate.isReady) runSnippets(settings.webSnippets.jsChangedSince(snippetsRan))
    }

    /** Code of each JavaScript snippet as it last ran in this page, by id, so an edit runs it again. */
    private val snippetsRan = mutableMapOf<String, String>()

    private fun runSnippets(snippets: List<NovelCodeSnippet>) {
        NovelWebSnippets.runner(snippets)?.let { webView.evaluateJavascript(it, null) }
        snippets.forEach { snippetsRan[it.id] = it.code }
    }

    // A chapter that lands before the page's own run would run its per-append code before the setup it
    // relies on, so those runs are counted and made after it, from the snippets as they stand then.
    private var appendsBeforeReady = 0

    private fun appendRunner(): String? =
        documentSettings?.webSnippets?.js?.filter { it.runOnAppend }?.let(NovelWebSnippets::runner)

    /** Re-decides every seam the document holds, each named by the chapter it introduces, since the
     *  page cannot tell which of its seams the setting hides. The end marker shows either way. */
    private fun redrawSeams() {
        val _ = held.zipWithNext { finished, next ->
            val seam = NovelSeam.between(finished, next).drawn(documentSettings?.alwaysShowChapterTransition)
            runOrQueue(
                "rkReader.setSeam(${JSONObject.quote(next.chapterId.toString())}, " +
                    "${seam?.let(::seamJson) ?: "null"});",
            )
        }
    }

    /** The variable above already names the new family; without its face the text falls back. */
    private fun swapFontFace(family: String) {
        faceFamily = family
        faceJob?.cancel()
        faceJob = scope.launch {
            // Resolving a user's font can copy it out of their storage folder, which stays off this thread.
            val js = withContext(Dispatchers.Default) {
                val source = webFonts.url(fontManager, family)
                "rkReader.setFontFace(${JSONObject.quote(NovelWebDocument.fontFace(family, source))});"
            }
            runOrQueue(js)
        }
    }

    /**
     * Auto-scroll, run by the page. The speed is held because the document is rebuilt on every chapter
     * and starts with the scroller stopped, so it is pushed again from the page's ready report. The
     * engine sends its stop after [destroy] when the viewport is replaced, which must not reach the
     * destroyed WebView.
     */
    override val autoScroll: ViewportAutoScroll = if (paged) {
        ViewportAutoScroll.Stepped(autoScrollInterval, shownPage) { turnPage(forward = true, byReader = false) }
    } else {
        ViewportAutoScroll.Continuous(
            autoScrollSpeed,
            heldKeySpeed = { heldKeySpeed(webView.height, context.resources.displayMetrics.density) },
        ) { pixelsPerFrame ->
            autoScrollPixelsPerFrame = pixelsPerFrame
            if (scope.isActive) pushAutoScroll()
        }
    }

    private fun pushAutoScroll() {
        // Negative scrolls back, for a held key.
        val js = if (autoScrollPixelsPerFrame != 0f) {
            "if (window.rkReader) rkReader.autoScrollStart($autoScrollPixelsPerFrame);"
        } else {
            "if (window.rkReader) rkReader.autoScrollStop();"
        }
        webView.evaluateJavascript(js, null)
    }

    /** A tap the page passed up, read through the session's tap zones as the native renderer reads one. */
    private fun onPageTap(x: Float, y: Float) {
        // A spread's zones are across both pages, where the page only knows the half it was touched on.
        val (zoneX, zoneY) = spreadHost?.tapPoint() ?: (x to y)
        NovelTapZones.tapAction(documentSettings?.tapZones, zoneX, zoneY, pageLayout.isRtl)?.let(::perform)
    }

    /** What a tap zone or a key asked for. */
    private fun perform(action: ViewerNavigation.Action) {
        when (action) {
            ViewerNavigation.Action.MENU -> callbacks.onToggleMenu()
            ViewerNavigation.Action.BACKWARD -> if (paged) {
                turnPage(
                    forward = false,
                )
            } else {
                scrollByFraction(-NovelTapZones.SCROLL_FRACTION)
            }
            ViewerNavigation.Action.FORWARD -> if (paged) {
                turnPage(
                    forward = true,
                )
            } else {
                scrollByFraction(NovelTapZones.SCROLL_FRACTION)
            }
        }
    }

    /** Where the reader is: the chapter, how far down its item, where the column stands, and every held item's height. */
    private class Where(
        val chapterId: Long,
        val y: Float,
        val columnY: Float,
        val resume: ChapterProgress.Percent?,
        val heights: Map<Long, Double>,
        val contentHeight: Double,
    )

    private suspend fun where(cancelResume: Boolean = false): Where? {
        val json = query("rkReader.paged.where($cancelResume);") ?: return null
        return runCatching {
            val at = JSONObject(json)
            val heights = at.getJSONObject("heights")
            Where(
                chapterId = at.getString("id").toLong(),
                y = at.getDouble("y").toFloat(),
                columnY = at.getDouble("columnY").toFloat(),
                resume = at.optDouble("resume").takeIf { it in 0.0..1.0 }?.let { ChapterProgress.Percent.of(it) },
                heights = heights.keys().asSequence().associate { it.toLong() to heights.getDouble(it) },
                contentHeight = at.getDouble("contentHeight"),
            )
        }.getOrNull()
    }

    /** [chapterId]'s pages, measured again only once its item or the page has changed height. */
    private suspend fun pagesOf(chapterId: Long, at: Where): List<NovelPaging.Page>? {
        val height = at.heights[chapterId] ?: return null
        measuredPages[chapterId]?.takeIf { it.height == height && it.contentHeight == at.contentHeight }
            ?.let { return it.pages.takeIf { pages -> pages.isNotEmpty() } }
        val json = query("rkReader.paged.measure(${JSONObject.quote(chapterId.toString())});") ?: return null
        val measured = runCatching {
            val result = JSONObject(json)
            val boxes = result.getJSONArray("bands")
            val bands = List(boxes.length()) { i ->
                val box = boxes.getJSONArray(i)
                NovelPaging.Band(box.getDouble(0).toFloat(), box.getDouble(1).toFloat(), box.getBoolean(2))
            }
            val contentHeight = result.getDouble("contentHeight")
            MeasuredPages(
                result.getDouble("height"),
                contentHeight,
                NovelPaging.cut(bands, contentHeight.toFloat()),
                textTop = result.getDouble("textTop").toFloat(),
                scrollable = result.getDouble("scrollable").toFloat(),
            )
        }.getOrNull() ?: return null
        measuredPages[chapterId] = measured
        return measured.pages.takeIf { it.isNotEmpty() }
    }

    /** Turns a page by [NovelPaging.turn], into the chapter beside this one at either end, and past the window by
     *  stepping chapters, as a scroll's swipe does. */
    private fun turnPage(forward: Boolean, byReader: Boolean = true) {
        if (resumeVeil.isUp) return
        if (byReader) callbacks.onReaderTurned() else callbacks.onAutoScrolled()
        scope.launch {
            paging.withLock {
                val at = where(cancelResume = true) ?: return@withLock
                val pages = pagesOf(at.chapterId, at) ?: return@withLock
                val index = NovelPaging.pageAt(pages, at.y)
                val window = held.map { it.chapterId }
                val turn = if (spreadHost != null) {
                    NovelSpreads.turn(window, at.chapterId, pages, index, forward)
                } else {
                    NovelPaging.turn(window, at.chapterId, index, pages.size, forward)
                }
                if (turn is NovelPaging.Turn.Beyond) {
                    callbacks.onStepChapter(turn.forward)
                    return@withLock
                }
                val sliding = documentSettings?.pageTransitions == true
                // The slide holds its own copy over the move; without one the spread's copy hides it.
                if (!sliding && spreadHost != null) {
                    suspendCancellableCoroutine { done -> spreadHost.hold { done.resume(Unit) } }
                }
                if (sliding) {
                    suspendCancellableCoroutine { done ->
                        slide.turn(leftward = forward != pageLayout.isRtl) { done.resume(Unit) }
                    }
                }
                when (turn) {
                    is NovelPaging.Turn.Within -> showPage(at.chapterId, pages, turn.index, sliding)
                    is NovelPaging.Turn.FirstOf -> pagesOf(turn.chapterId, at)?.let {
                        showPage(turn.chapterId, it, 0, sliding)
                    }
                    is NovelPaging.Turn.LastOf ->
                        pagesOf(turn.chapterId, at)?.let { showPage(turn.chapterId, it, it.lastIndex, sliding) }
                    is NovelPaging.Turn.Beyond -> Unit
                }
                callbacks.onPageTurned()
            }
        }
    }

    private suspend fun seekPage(progress: ChapterProgress, at: Where) {
        val shownPages = pagesOf(at.chapterId, at) ?: return
        // On a seam's page the slider is the chapter last reported, which the reader has not left.
        val onSeam = NovelPaging.isSeam(shownPages, NovelPaging.pageAt(shownPages, at.y))
        val chapterId = visibleChapterId?.takeIf { onSeam && it in at.heights } ?: at.chapterId
        val pages = pagesOf(chapterId, at) ?: return
        val index = when (progress) {
            is ChapterProgress.Pages -> NovelPaging.indexFor(progress.fraction, pages)
            is ChapterProgress.Percent -> {
                val measured = measuredPages[chapterId] ?: return
                NovelPaging.landingIndex(pages, progress, measured.textTop, measured.scrollable)
            }
        }
        showPage(chapterId, pages, index, finishResume = at.resume != null)
    }

    /** Puts the page holding the reading line back on screen whole, after anything but a page being shown moved
     *  the column: a landing, a reflow, a picture arriving, a chapter joining, a read-aloud follow. */
    private fun requestSnap() {
        if (!paged || snapQueued) return
        snapQueued = true
        scope.launch {
            paging.withLock {
                snapQueued = false
                val joinsSeen = opening?.joins
                val at = where() ?: return@withLock
                // A late picture changes the page containing the saved percentage. Measure it again
                // even if its placeholder had the same height.
                (at.resume ?: openingShare)?.let { share ->
                    openingShare = null
                    if (at.resume != null) measuredPages.remove(at.chapterId)
                    seekPage(share, at)
                    return@withLock
                }
                val pages = pagesOf(at.chapterId, at) ?: return@withLock
                val index = leftOf(pages, NovelPaging.pageAt(pages, at.y))
                val shown = shownPage.value.key == (at.chapterId to index)
                // A chapter joining above a seam's page draws it a card the spread was placed without.
                val cardStale = spreadHost != null &&
                    spreadHost.showsCard != (pages[index].seam && seamAbove(at.chapterId) != null)
                if (!cardStale && shown && abs(at.columnY - pages[index].top) < 1f &&
                    pages[index].height == shownHeight
                ) {
                    // A copy held over a move that left the page where it was (an eviction below it) comes down here.
                    spreadHost?.release()
                    pageSettled(joinsSeen)
                    return@withLock
                }
                showPage(at.chapterId, pages, index, keepLine = true)
            }
        }
    }

    /** The height of the page last shown, which the page's mask was drawn for. */
    private var shownHeight = 0f

    /** Chapters whose end has been reported, each once per document. */
    private val reportedEnds = mutableSetOf<Long>()

    /** A chapter whose last page is shown while its pictures still land, which measure it short until they do. */
    private var endWaitingOnPictures: Long? = null

    private fun reportEnd(chapterId: Long) {
        endWaitingOnPictures = null
        if (reportedEnds.add(chapterId)) callbacks.onChapterEndSeen(chapterId)
    }

    /** The first page of the spread page [index] is on, which is the page shown: [index] itself without one. */
    private fun leftOf(pages: List<NovelPaging.Page>, index: Int) =
        if (spreadHost != null) NovelSpreads.leftOf(pages, index) else index

    /** The page the reader has read to at page [index]: a spread's second page when it has one. */
    private fun readTo(pages: List<NovelPaging.Page>, index: Int) =
        if (spreadHost != null) NovelSpreads.readTo(pages, index) else index

    /** The seam above [chapterId], as [insert] built the page's own, which a spread draws across both its pages. */
    private fun seamAbove(chapterId: Long): NovelSeam? {
        val at = held.indexOfFirst { it.chapterId == chapterId }
        val finished = held.getOrNull(at - 1) ?: return null
        return NovelSeam.between(finished, held[at]).drawn(documentSettings?.alwaysShowChapterTransition)
    }

    /**
     * Sets the spread on [host] once the page has painted the move: the view follows the page's scroll a frame or
     * more later, and halves set before that showed the old place beside the new one.
     */
    private fun placeSpread(
        host: NovelSpreadHost,
        chapterId: Long,
        page: NovelPaging.Page,
        second: NovelPaging.Page?,
        measured: MeasuredPages,
        marginTop: Double,
    ) {
        val density = context.resources.displayMetrics.density
        oncePainted {
            host.place(
                (marginTop * density).toFloat(),
                page.height * density,
                second?.let { (it.top - page.top) * density },
                (second?.height ?: 0f) * density,
                card = if (page.seam) seamAbove(chapterId) else null,
                cardColor = documentSettings?.let { readerTextColorInt(it.textColor) } ?: 0,
                cardPage = (measured.contentHeight * density).toInt(),
            )
        }
    }

    private fun showPage(
        chapterId: Long,
        pages: List<NovelPaging.Page>,
        picked: Int,
        sliding: Boolean = false,
        keepLine: Boolean = false,
        finishResume: Boolean = false,
    ) {
        // Gone only once a new document cleared them, which leaves nothing of this chapter to show.
        val measured = measuredPages[chapterId] ?: return
        val index = leftOf(pages, picked.coerceIn(pages.indices))
        // A spread is read to its second page, whose number it shows, as manga's does.
        val readTo = readTo(pages, index)
        val progress = NovelPaging.progressOf(pages, readTo, measured.textTop, measured.scrollable)
        // Null on a seam's page, which reports nothing, so the number shown stays the page turned from.
        val count = NovelPaging.countOf(pages, readTo)
        val page = pages[index]
        val second = spreadHost?.let { NovelSpreads.partnerOf(pages, index) }?.let(pages::get)
        val secondJs = second?.let { "{shift: ${it.top - page.top}, height: ${it.height}}" } ?: "null"
        shownHeight = page.height
        val key = chapterId to index
        val joinsSeen = opening?.joins
        val viewYBefore = webView.scrollY
        // The page answers whether the chapter's pictures have landed, and reports when they do, so auto-scroll
        // counts a page's time from then, as the native renderer does.
        runOrQueue(
            "rkReader.paged.show(${JSONObject.quote(chapterId.toString())}, ${page.top}, ${page.height}, " +
                "${progress.hundredths.toDouble() / ChapterProgress.Percent.FULL}, $keepLine, " +
                "${NovelPaging.isSeam(pages, index)}, $secondJs, $finishResume);",
        ) { answer ->
            val shown = answer?.let { runCatching { JSONObject(it) }.getOrNull() }
            if (finishResume && shown == null) return@runOrQueue
            shownPage.value = ShownPage(key, ready = shown?.optBoolean("landed", true) ?: true)
            count?.let { (shownIndex, of) -> callbacks.onPageShown(shownIndex, of) }
            // Paged, by the page shown (NovelPaging.showsEnd), and once the chapter's pictures have landed.
            endWaitingOnPictures = null
            if (shown?.optBoolean("provisional") != true && NovelPaging.showsEnd(pages, readTo)) {
                if (shown?.optBoolean("landed", true) !=
                    false
                ) {
                    reportEnd(chapterId)
                } else {
                    endWaitingOnPictures = chapterId
                }
            }
            // The view's own scroll follows the page's a moment later, and until it does the old place shows.
            if (shown?.optBoolean("moved") == true && webView.scrollY == viewYBefore) viewScrollBehind = true
            // The copy stays over the old page until the new one is painted, or the old one would slide in. A spread
            // is placed once painted too, and its tiles take a few frames more.
            spreadHost?.let { host ->
                placeSpread(host, chapterId, page, second, measured, shown?.optDouble("marginTop") ?: 0.0)
            }
            when {
                spreadHost == null -> if (sliding) oncePainted(slide::pageDrawn)
                sliding -> oncePainted { spreadHost.afterTiles(slide::pageDrawn) }
                else -> oncePainted(spreadHost::release)
            }
            pageSettled(joinsSeen)
        }
    }

    /**
     * A paged document's opening, until its veil drops: once a page is on screen, the chapter before has
     * joined, and the page shown after that join has settled. Each join moves the column and the page is
     * shown again, so lifting at the first page let the reader watch it jump. [VEIL_CAP_MS] still bounds it.
     */
    private class Opening {
        var previousJoining = false

        /** Chapters joined above so far, and the count a page last settled at: one shown before the latest
         *  join is about to move. None has settled before the first page. */
        var joins = 0
        var settledAtJoins = -1
    }

    private var opening: Opening? = null

    /** A page is on screen where the column stopped, shown or found there by a snap begun after [joinsSeen]
     *  joins; one begun before a later join does not count, since that join moved it. */
    private fun pageSettled(joinsSeen: Int?) {
        val open = opening ?: return
        if (joinsSeen != open.joins) return
        open.settledAtJoins = open.joins
        liftOpeningVeil()
    }

    private fun liftOpeningVeil() {
        val open = opening ?: return
        if (open.previousJoining || open.settledAtJoins != open.joins) return
        opening = null
        dropVeilOncePainted()
    }

    override fun setPreviousJoining(joining: Boolean) {
        val open = opening ?: return
        open.previousJoining = joining
        liftOpeningVeil()
    }

    /** Scrolls by a signed fraction of the screen (positive = forward), through the page's own
     *  relative animation so a volume press moves exactly as a tap does. */
    private fun scrollByFraction(fraction: Float) {
        callbacks.onReaderTurned()
        webView.evaluateJavascript(
            "if (window.rkReader) rkReader.scrollSmoothlyBy(window.innerHeight * $fraction);",
            null,
        )
    }

    // The renderer holds a window, so the host drives these rather than reloading the document.
    override val window: ChapterWindow
        get() = this

    override suspend fun append(chapter: NovelReaderViewModel.LoadedChapter) =
        insert(chapter, atStart = false)

    override suspend fun prepend(chapter: NovelReaderViewModel.LoadedChapter) =
        insert(chapter, atStart = true)

    /** Nothing is compensated here: the page holds the reader's line itself when content lands above it,
     *  at scroll offset zero as anywhere else (`place` in reader.js). */
    private suspend fun insert(chapter: NovelReaderViewModel.LoadedChapter, atStart: Boolean) {
        // The page drops a chapter it already holds, so this list does too.
        if (held.any { it.chapterId == chapter.chapterId }) return
        val seam = if (atStart) {
            held.firstOrNull()?.let { NovelSeam.between(chapter, it) }
        } else {
            held.lastOrNull()?.let { NovelSeam.between(it, chapter) }
        }?.drawn(documentSettings?.alwaysShowChapterTransition)
        held.add(if (atStart) 0 else held.size, chapter)
        // The column moves under the page shown, which is shown again once the snap that follows has run.
        if (atStart) opening?.let { it.joins++ }
        val verb = if (atStart) "prependChapter" else "appendChapter"
        // Its own base, since the document's is the opened chapter's and a neighbour can come from a
        // download or, in a merged series, another site.
        val baseUrl = NovelChapterAddress.trustedBase(chapter.baseUrl)?.let(JSONObject::quote) ?: "null"
        val seamJs = seam?.let(::seamJson)?.toString() ?: "null"
        // Off the main thread for the reason the document build is: a downloaded chapter carries its
        // images inline, so escaping it and copying the result runs past a frame on the string alone.
        val js = withContext(Dispatchers.Default) {
            "rkReader.$verb(" +
                "${JSONObject.quote(chapter.chapterId.toString())}, " +
                "${JSONObject.quote(webImages.rewrite(chapter.html, chapter.baseUrl, chapter.sourceId))}, " +
                "$baseUrl, " +
                "$seamJs);"
        }
        // Ahead of the chapter, so it never draws without the stylesheet its source ships.
        chapter.sourceStylesheet?.takeIf { sourceStylesheets.add(it) }?.let {
            runOrQueue("rkReader.addSourceCss(${NovelWebDocument.sourceCssLiteral(it.css)});")
        }
        runOrQueue(js)
        if (gate.isReady) appendRunner()?.let(::runOrQueue) else appendsBeforeReady++
        syncEnd()
    }

    /** Draws the end marker below the last chapter held when nothing follows it, and takes it away
     *  once that chapter is no longer the last one held. Outside the chapters, as a failure is. */
    private fun syncEnd() {
        val end = held.lastOrNull()?.let(NovelSeam::end)?.drawn(documentSettings?.alwaysShowChapterTransition)
        if (end == shownEnd) return
        shownEnd = end
        runOrQueue("rkReader.setEnd(${end?.let(::seamJson) ?: "null"});")
    }

    /** The marker's text, resolved here since the page has no resources. The labels are the document's.
     *  One with no next chapter is the end marker, which the page draws with the no-next notice. */
    private fun seamJson(seam: NovelSeam): JSONObject = JSONObject().apply {
        put("finished", JSONObject().put("title", seam.finishedTitle).put("downloaded", seam.finishedDownloaded))
        seam.nextTitle?.let { put("next", JSONObject().put("title", it).put("downloaded", seam.nextDownloaded)) }
        if (seam.missingChapters > 0) {
            put(
                "missing",
                context.pluralStringResource(
                    MR.plurals.missing_chapters_warning,
                    seam.missingChapters,
                    seam.missingChapters,
                ),
            )
        }
    }

    override fun evict(chapterId: Long) {
        held.removeAll { it.chapterId == chapterId }
        measuredPages.remove(chapterId)
        val evict = {
            runOrQueue("rkReader.evictChapter(${JSONObject.quote(chapterId.toString())});")
            syncEnd()
        }
        // Dropping a chapter above moves the column, which a spread's copy hides until the snap after it paints.
        spreadHost?.hold(evict) ?: evict()
    }

    /** Runs [js] against the page, or holds it in order until the page says it has an engine. */
    private fun runOrQueue(js: String, onResult: ((String?) -> Unit)? = null) {
        val call = PendingCall(js, onResult)
        if (onResult != null) awaitingResult += call
        if (gate.isReady) {
            evaluate(call)
        } else {
            pendingWindowVerbs += call
        }
    }

    private fun evaluate(call: PendingCall) {
        val answer = call.onResult?.let { onResult ->
            ValueCallback<String> { if (awaitingResult.remove(call)) onResult(it) }
        }
        webView.evaluateJavascript("if (window.rkReader) ${call.js}", answer)
    }

    /**
     * A document being replaced will never answer, so whoever waits on one of its calls hears null.
     * Cleared before anyone hears it, since a caller resumed here can queue a call for the next document.
     */
    private fun dropPendingCalls() {
        pendingWindowVerbs.clear()
        appendsBeforeReady = 0
        val unanswered = awaitingResult.toList()
        awaitingResult.clear()
        unanswered.forEach { it.onResult?.invoke(null) }
    }

    /** What [js] evaluates to in the page, as JSON, or null for a null or a page replaced before it answered. */
    private suspend fun query(js: String): String? = withContext(Dispatchers.Main.immediate) {
        suspendCancellableCoroutine { continuation ->
            runOrQueue(js) { result -> if (continuation.isActive) continuation.resume(result.takeIf { it != "null" }) }
        }
    }

    override val readAloud: ReadAloudSurface = object : ReadAloudSurface {
        override fun translationOf(chapterId: Long) = held.firstOrNull { it.chapterId == chapterId }?.translation

        override suspend fun paragraphs(chapterId: Long): List<String>? {
            val json = query("rkReader.readAloud.paragraphs(${JSONObject.quote(chapterId.toString())});") ?: return null
            // The page's script can overwrite rkReader, so an answer that will not read is no answer.
            return runCatching { JSONArray(json).let { array -> List(array.length(), array::getString) } }.getOrNull()
        }

        override suspend fun firstVisibleParagraph(): ReadAloudPosition? {
            val json = query("rkReader.readAloud.firstVisible();") ?: return null
            return runCatching {
                val position = JSONObject(json)
                ReadAloudPosition(position.getString("id").toLong(), position.getInt("paragraph"))
            }.getOrNull()
        }

        override fun highlight(position: ReadAloudPosition?, range: IntRange?, follows: Boolean) {
            val id = position?.let { JSONObject.quote(it.chapterId.toString()) } ?: "null"
            val from = range?.first ?: -1
            val to = range?.let { it.last + 1 } ?: -1
            runOrQueue("rkReader.readAloud.highlight($id, ${position?.paragraph ?: -1}, $from, $to, $follows);")
        }
    }

    override fun setObscured(top: Int, bottom: Int) {
        val density = context.resources.displayMetrics.density
        obscuredTop = top / density
        obscuredBottom = bottom / density
        pushObscured()
    }

    /** Pushed straight rather than queued, since the ready report pushes it again to each new page. */
    private fun pushObscured() {
        webView.evaluateJavascript(
            "if (window.rkReader) rkReader.readAloud.setObscured($obscuredTop, $obscuredBottom);",
            null,
        )
    }

    /** Raises or drops the veil, which drops by itself after [VEIL_CAP_MS]: a chapter script holding up the
     *  parse holds up the ready report, and the reader must still reach the page and the menu. */
    private fun raiseVeil(up: Boolean) {
        veilCap?.cancel()
        resumeVeil.set(up)
        // A paint still owed to an earlier drop must not take this veil down.
        if (up) {
            visualStateRequest++
            veilCap = scope.launch {
                delay(VEIL_CAP_MS)
                resumeVeil.set(false)
            }
        }
    }

    private var veilCap: Job? = null

    private fun dropVeilOncePainted() {
        val request = visualStateRequest
        oncePainted { if (request == visualStateRequest) raiseVeil(false) }
    }

    /**
     * Runs [action] once the page as it stands is on screen. The page answers as soon as its DOM has moved,
     * while the view's scroll and the WebView's paint follow later, so acting on the answer showed the place
     * it moved from.
     */
    private fun oncePainted(action: () -> Unit) {
        if (viewScrollBehind) {
            afterViewScroll += action
            return
        }
        webView.postVisualStateCallback(
            0L,
            object : WebView.VisualStateCallback() {
                override fun onComplete(requestId: Long) = action()
            },
        )
    }

    private var visualStateRequest = 0L

    /** The page moved its column and the view has not followed yet; what waits for a paint meanwhile waits for it. */
    private var viewScrollBehind = false
    private val afterViewScroll = mutableListOf<() -> Unit>()

    private fun viewScrollCaughtUp() {
        viewScrollBehind = false
        if (afterViewScroll.isEmpty()) return
        val waiting = afterViewScroll.toList()
        afterViewScroll.clear()
        waiting.forEach(::oncePainted)
    }

    private fun onPageReady(token: String) {
        if (!gate.markReady(token)) return
        // Ready follows the opening seek in the same task on the page, so the landed place is what shows. Paged,
        // the first page shown drops it instead.
        if (!paged) dropVeilOncePainted()
        // Ahead of the held calls, which can be read-aloud questions the covered edges answer.
        pushObscured()
        pendingWindowVerbs.forEach(::evaluate)
        pendingWindowVerbs.clear()
        pushAutoScroll()
        // After the held calls, so a snippet finds every chapter that arrived while the page loaded.
        documentSettings?.let { runSnippets(it.webSnippets.js) }
        appendRunner()?.let { runner -> repeat(appendsBeforeReady) { webView.evaluateJavascript(runner, null) } }
        appendsBeforeReady = 0
    }

    override fun setBoundaryFailures(
        previous: NovelReaderViewModel.BoundaryFailure?,
        next: NovelReaderViewModel.BoundaryFailure?,
    ) {
        if (previous != shownPrevious) {
            shownPrevious = previous
            pushBoundaryFailure(atStart = true, previous)
        }
        if (next != shownNext) {
            shownNext = next
            pushBoundaryFailure(atStart = false, next)
        }
    }

    /** The same heading, message and action NovelBoundaryFailureView draws, resolved here because the
     *  page has no resources. */
    private fun pushBoundaryFailure(atStart: Boolean, failure: NovelReaderViewModel.BoundaryFailure?) {
        val json = failure?.let {
            JSONObject()
                .put("heading", context.stringResource(MR.strings.chapter_load_failed))
                .put("message", it.message ?: JSONObject.NULL)
                .put("retry", context.stringResource(MR.strings.action_retry))
        }
        runOrQueue("rkReader.setBoundaryFailure($atStart, ${json ?: "null"});")
    }
}

/** How much of a script error a toast shows, which is enough to find it in the inspector. */
private const val CONSOLE_TOAST_CHARS = 120

/** Longer than the page's own wait for a landing's pictures, [CHAPTER_IMAGE_WAIT_MS] counted from its parse, so
 *  the veil drops on the page's ready report whenever there is one. */
internal const val VEIL_CAP_MS = CHAPTER_IMAGE_WAIT_MS * 2
