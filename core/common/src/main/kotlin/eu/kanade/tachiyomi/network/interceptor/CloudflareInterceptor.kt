package eu.kanade.tachiyomi.network.interceptor

import android.annotation.SuppressLint
import android.content.Context
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.webkit.ScriptHandler
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import eu.kanade.tachiyomi.network.AndroidCookieJar
import eu.kanade.tachiyomi.network.NetworkPreferences
import eu.kanade.tachiyomi.util.system.isOutdated
import eu.kanade.tachiyomi.util.system.toWebViewHeaders
import eu.kanade.tachiyomi.util.system.toast
import kotlinx.coroutines.CoroutineScope
import logcat.LogPriority
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.Response
import reikai.network.RepositoryIndexTooLargeException
import reikai.util.failureDetails
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.util.system.logcat
import tachiyomi.i18n.MR
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

class CloudflareInterceptor(
    private val context: Context,
    private val cookieManager: AndroidCookieJar,
    scope: CoroutineScope,
    defaultUserAgentProvider: () -> String,
    // RK -->
    private val networkPreferences: NetworkPreferences,
    private val flareSolverr: FlareSolverrClient,
    // RK <--
) : WebViewInterceptor(context, scope, defaultUserAgentProvider) {

    private val executor = ContextCompat.getMainExecutor(context)

    // RK: answers requests from inside a WebView where Cloudflare lets it in but issues no clearance.
    private val webViewFetcher = WebViewFetcher(context, networkPreferences.verboseLogging::get)

    // Requests to a host share its lock while a challenge is solved under it alone, so concurrent requests wait for
    // one WebView instead of each opening their own
    private val hostLocks = ConcurrentHashMap<String, ReentrantReadWriteLock>()

    // RK --> when each host was last solved, numbered by [solveCount]. A WebView fetch reads its landing site's
    // clearance only once it returns, outside any lock, so a sibling's solve that finished meanwhile looks like the
    // clearance it was challenged under; a solve numbered after its fetch began means retry, not solve again.
    private val solveCount = AtomicLong()
    private val solvedAt = ConcurrentHashMap<String, Long>()

    private fun markSolved(host: String) {
        solvedAt[host] = solveCount.incrementAndGet()
    }

    // When each host's solve last gave up, on the same numbering. A request queued behind it fails with its error
    // rather than open another WebView on the same challenge; one made after it gets its own attempt.
    private val failedAt = ConcurrentHashMap<String, Long>()

    private fun markFailed(host: String) {
        failedAt[host] = solveCount.incrementAndGet()
    }

    private fun failedSince(url: HttpUrl, since: Long): Boolean = (failedAt[url.host] ?: 0L) > since
    // RK <--

    private val listenerScript = """
        addEventListener("message", ({data}) => {
            if (data?.source === "cloudflare-challenge") {
                mihon?.postMessage(data.event);
            }
        })
    """.trimIndent()

    override fun shouldIntercept(response: Response): Boolean {
        // Check if Cloudflare anti-bot is on
        // Checking the cf-mitigated header is the official way to detect a Cloudflare challenge:
        // https://developers.cloudflare.com/cloudflare-challenges/challenge-types/challenge-pages/detect-response/
        return isCloudflareChallenge(response.headers) // RK: the rule moved below, shared with the WebView fetch
    }

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val lock = hostLocks.computeIfAbsent(request.url.host) { ReentrantReadWriteLock() }
        val since = solveCount.get() // RK: see solvedAt

        val (response, clearance) = lock.read {
            val response = chain.proceed(request)
            if (!shouldIntercept(response)) return response
            // RK: the challenged page's, since a redirect can put the challenge on another site
            response to clearance(response.request.url)
        }

        // RK -->
        // A host a route already answers needs no solve, so its answers are fetched outside the write lock,
        // side by side, rather than one at a time under it. Only a first solve is single-flight.
        answerKnown(chain, request, response)?.let { return it }
        // RK <--

        // write releases the read hold of a request made from within another to the same host, like an extension
        // refreshing a token, which would otherwise wait on itself
        // RK --> a sibling's solve may have left the host to a route that answers itself, whose answer is
        //     fetched outside the lock too; one that turned out challenged again forgot the host, so the
        //     request starts over. The clearance is the challenged page's.
        //     A challenge a redirect put on another host is solved under that host's lock too, as a WebView
        //     fetch's hop is, or requests sent there from different hosts each ran a WebView.
        val challenged = response.request.url
        val known = lock.write {
            when {
                knowsRoute(request, response.request) -> true
                // Another request may have solved the challenge while this one waited
                cleared(challenged, clearance, since) -> {
                    response.close()
                    false
                }
                else -> underHostLock(challenged.host.takeIf { it != request.url.host }) {
                    if (cleared(challenged, clearance, since)) {
                        response.close()
                        return@underHostLock false
                    }
                    // Only the WebView failed there: a solve the server could carry never records a failure
                    val webViewFailed = failedSince(challenged, since)
                    if (webViewFailed && !flareSolverr.handles(request)) {
                        response.close()
                        // Fails as the solve it queued behind did, with the same page to open
                        val _ = bypassing(request, response) { throw CloudflareBypassException() }
                    }
                    if (webViewFailed || !prepareWebView()) {
                        // The server needs no WebView, so it is what a device without one, or a host whose
                        // WebView solve just failed, is left with
                        if (!flareSolverr.handles(request)) return response
                        flareSolverr.markWebViewUnsolvable(request.url.host)
                        return bypassing(request, response) {
                            response.close()
                            flareSolverr.resolve(request, chain.cookieJar)
                        } ?: response
                    }
                    solve(chain, request, response)?.let { return it } // a route that answers the request itself
                    false
                }
            }
        }
        if (known) {
            return answerKnown(chain, request, response) ?: run {
                response.close()
                intercept(chain)
            }
        }
        // RK <--

        return chain.proceed(request)
    }

    override fun intercept(chain: Interceptor.Chain, request: Request, response: Response): Response {
        // RK: unreached while intercept(chain) is overridden, which the base declares abstract; answers as that does
        return answerKnown(chain, request, response) ?: solve(chain, request, response) ?: chain.proceed(request)
    }

    private fun clearance(url: HttpUrl): String? {
        return cookieManager.clearanceFor(url)?.value // RK: the rule shared with the rest of the bypass
    }

    private fun isCleared(url: HttpUrl, previousClearance: String?): Boolean {
        val clearance = clearance(url)
        return !clearance.isNullOrBlank() && clearance != previousClearance
    }

    // RK --> cleared since the challenge, or solved by a sibling after this request left, which reads the
    //     sibling's fresh clearance as the one it was challenged under; [since] is [solveCount] as it left.
    private fun cleared(url: HttpUrl, previousClearance: String?, since: Long): Boolean =
        isCleared(url, previousClearance) || (solvedAt[url.host] ?: 0L) > since

    /** [block] under [host]'s write lock, or as it is when there is no other host to hold. */
    private inline fun <T> underHostLock(host: String?, block: () -> T): T =
        host?.let { hostLocks.computeIfAbsent(it) { ReentrantReadWriteLock() }.write(block) } ?: block()
    // RK <--

    // RK -->
    // The server's route, for a host it is in use for and already solves.
    private fun serverAnswers(request: Request): Boolean =
        flareSolverr.handles(request) && flareSolverr.shouldSkipWebView(request.url.host)

    // [fetchRequest] is the challenged request as it reached the challenged host: the application interceptors'
    // headers, less what OkHttp drops on a redirect to another host (Authorization).
    private fun knowsRoute(request: Request, fetchRequest: Request): Boolean = serverAnswers(request) ||
        webViewAnswers(request, fetchRequest)

    // The WebView fetch's route, for a host the server is not in use for.
    private fun webViewAnswers(request: Request, fetchRequest: Request): Boolean =
        !flareSolverr.handles(request) && webViewFetcher.serves(fetchRequest)

    /**
     * The answer from a route that already serves this host, which needs no solve and so no write lock;
     * null when none does, or the WebView fetch is challenged now too, and the request needs a solve.
     */
    private fun answerKnown(chain: Interceptor.Chain, request: Request, response: Response): Response? =
        bypassing(request, response) { challengeUrl ->
            val fetchRequest = response.request
            when {
                // FlareSolverr returns a fully-fetched response, so serve it directly. Replaying its
                // cookies through OkHttp doesn't work for hosts on Cloudflare's stricter bot-management
                // tier (cf_clearance is bound to a TLS / __cf_bm fingerprint OkHttp can't reproduce).
                serverAnswers(request) -> {
                    response.close()
                    flareSolverr.resolve(request, chain.cookieJar)
                }
                // Not knowsRoute: a sibling's solve can leave the host to the server after the check
                // above, which would send a request the server carries into the WebView.
                webViewAnswers(request, fetchRequest) -> {
                    // Closed first, as solve does: OkHttp refuses the chain a redirect hop while it is open.
                    response.close()
                    clearClearance(request.url, challengeUrl)
                    val since = solveCount.get()
                    when (val outcome = webViewFetcher.fetch(chain, fetchRequest)) {
                        is WebViewFetcher.Outcome.Served -> served(chain, outcome.response, since)
                        // As a failed solve, so the caller can still offer the blocked page to open.
                        is WebViewFetcher.Outcome.Failed -> {
                            logcat(LogPriority.WARN) { "WebView fetch failed ${outcome.error.failureDetails()}" }
                            throw CloudflareBypassException()
                        }
                        // The WebView is challenged now too, so a solve may issue a clearance again.
                        WebViewFetcher.Outcome.Challenged -> {
                            webViewFetcher.forget(fetchRequest)
                            null
                        }
                    }
                }
                else -> null
            }
        }
    // RK <--

    // RK: returns null for "solved, retry the request"; the bypass server and the WebView fetch answer
    //     it themselves, which the retry must not repeat.
    private fun solve(chain: Interceptor.Chain, request: Request, response: Response): Response? =
        bypassing(request, response) { challengeUrl ->
            response.close()
            clearClearance(request.url, challengeUrl)
            val oldClearance = clearance(challengeUrl)

            // RK -->
            val host = request.url.host
            val fsActive = flareSolverr.handles(request)

            // The challenged request as it reached the challenged host, less what a cross-host redirect dropped.
            val fetchRequest = response.request

            try {
                // One solve per host is the host lock's job; a sibling that queued behind
                // this one re-checks the jar and never reaches here.
                // With the headers that reached the challenged host: OkHttp dropped Authorization
                // on a redirect to another host, and the WebView must not hand it to that site.
                resolveWithWebView(
                    request.newBuilder().headers(fetchRequest.headers).build(),
                    challengeUrl,
                    oldClearance,
                )
                markSolved(challengeUrl.host)
            } catch (e: CloudflareBypassException) {
                if (!fsActive) {
                    // Cloudflare may let the WebView in without a challenge, which issues no
                    // clearance to retry with, so the WebView answers the request itself.
                    val since = solveCount.get()
                    val outcome = webViewFetcher.fetch(chain, fetchRequest)
                    if (outcome is WebViewFetcher.Outcome.Failed) {
                        logcat(LogPriority.WARN) { "WebView fetch failed ${outcome.error.failureDetails()}" }
                    }
                    if (outcome !is WebViewFetcher.Outcome.Served) {
                        markFailed(challengeUrl.host)
                        throw e
                    }
                    val _ = webViewFetcher.markServed(fetchRequest)
                    return@bypassing served(chain, outcome.response, since)
                }
                // Don't re-pay the 30s WebView timeout on later requests to a host the WebView
                // can't clear: mark it so subsequent requests go straight to FlareSolverr.
                flareSolverr.markWebViewUnsolvable(host)
                return@bypassing flareSolverr.resolve(request, chain.cookieJar)
            }

            // WebView path: retry the request normally. Returning null lets intercept do that
            // outside the per-host write lock, so the next challenged request is not queued behind
            // this one's retry. A host FlareSolverr pinned gets its User-Agent from the network
            // interceptor in pinFlareSolverrUserAgents, which every retry passes.
            null
            // RK <--
        }

    // RK --> the challenge page and failure handling upstream keeps in solve, shared with answerKnown.
    private inline fun bypassing(
        request: Request,
        response: Response,
        block: (challengeUrl: HttpUrl) -> Response?,
    ): Response? {
        // The challenge may be served after a redirect, and this is an application
        // interceptor, so chain.request() holds the URL from before it. Everything the
        // WebView does has to key off the page the challenge is actually on, or the probe
        // is scoped to an origin the document never has and the solve watches nothing.
        // The method is read there too, since a 303 turns a POST into a GET.
        val challenged = response.request
        // A WebView can only load a page with GET, and loading the url of another method usually reaches an
        // endpoint that answers GET without a challenge to solve. The clearance covers the whole site, so it's
        // earned on the site's root page instead.
        val challengeUrl = if (challenged.method == "GET") {
            challenged.url
        } else {
            challenged.url.newBuilder().encodedPath("/").query(null).fragment(null).build()
        }
        try {
            return block(challengeUrl)
        }
        // Because OkHttp's enqueue only handles IOExceptions, wrap the exception so that
        // we don't crash the entire app
        catch (e: CloudflareBypassException) {
            // Carry the blocked URL so the caller can open that page for the user to solve. A GET
            // opens the page asked for, since the root often is not challenged at all; any other
            // method opens the page the solve ran on: its own root, or the GET a redirect made of it.
            throw CloudflareBypassIOException(
                context.stringResource(MR.strings.information_cloudflare_bypass_failure),
                (e.blockedUrl ?: if (request.method == "GET") request.url else challengeUrl).toString(),
                e,
            )
        } catch (e: Exception) {
            if (e is RepositoryIndexTooLargeException) throw e
            throw IOException(e)
        }
    }
    // RK <--

    // RK --> a WebView fetch hands a redirect to another site to OkHttp past this interceptor, so a
    //     challenge there is solved on that site and the hop retried, as on OkHttp's own redirect.
    // [since] is [solveCount] as the fetch began, see [solvedAt].
    private fun served(chain: Interceptor.Chain, response: Response, since: Long): Response {
        val hop = webViewFetchChallengedHop(response) ?: return response
        response.close()
        val challenged = clearance(hop.url)
        // Under the hop's own host lock, as a direct request's solve is, or requests sent there together
        // each ran a WebView and cleared the clearance the other earned. A cross-site lock cycle would
        // need two sites redirecting into each other, which no browser follows.
        hostLocks.computeIfAbsent(hop.url.host) { ReentrantReadWriteLock() }.write {
            if (cleared(hop.url, challenged, since)) return@write
            // Open in WebView then opens the page that is challenged, not the site that sent it there.
            if (failedSince(hop.url, since)) throw CloudflareBypassException(hop.url)
            clearClearance(hop.url)
            try {
                resolveWithWebView(hop, hop.url, clearance(hop.url))
                markSolved(hop.url.host)
            } catch (_: CloudflareBypassException) {
                markFailed(hop.url.host)
                throw CloudflareBypassException(hop.url)
            }
        }
        return chain.proceed(hop)
    }
    // RK <--

    // RK: a redirect can put the challenge on a different host than the one asked for, so both are
    //     cleared. Removal expands to the parent domains, which is where Cloudflare stores this.
    //     By scheme too, since an http address does not see the Secure clearance its https one holds.
    private fun clearClearance(vararg urls: HttpUrl) =
        urls.distinctBy { it.scheme to it.host }.forEach { cookieManager.remove(it, COOKIE_NAMES, 0) }

    @SuppressLint("SetJavaScriptEnabled")
    private fun resolveWithWebView(originalRequest: Request, challengeUrl: HttpUrl, originalClearance: String?) {
        // We need to lock this thread until the WebView finds the challenge solution url, because
        // OkHttp doesn't support asynchronous interceptors.
        val latch = CountDownLatch(1)

        var webview: WebView? = null
        var listenerScriptHandler: ScriptHandler? = null
        val useIsolatedWorld = WebViewFeature.isFeatureSupported(WebViewFeature.JS_INJECTION_IN_FRAME_AND_WORLD)

        var challengeFound = false
        var cloudflareBypassed = false
        var challengeFailed = false
        var isRenderProcessGone = false

        val origRequestUrl = challengeUrl.toString() // RK: the page the challenge is on, after redirects
        val challengeHost = challengeUrl.host
        val headers = originalRequest.headers.toWebViewHeaders()
        // RK: the solver's origin rule is the WebView fetch's, custom port included, or the probe
        //     would never run on a page served from one.
        val origin = webViewFetchOrigin(challengeUrl)
        // RK: the solver presses the checkbox an interactive challenge is waiting on, so with it
        //     armed that challenge is no longer a reason to give up. Off by default, and with no
        //     window it arms only when the separate background switch is on.
        //     It is null until the solver arms, and is the only thing the outcome is read from.
        val solve = AtomicReference<TurnstileSolver.Solve?>()
        val solverWanted = networkPreferences.enableTurnstileSolver.get()

        // RK: setup runs after the caller has left this thread. A provider error must release the wait.
        fun openPage(webview: WebView) {
            fun onChallengeEvent(event: String) {
                // RK -->
                // Every event, logged so a stalled solve leaves a trace of what the challenge did.
                // Truncated: on the fallback bridge any script on the page can send anything.
                logcat { "Turnstile[$challengeHost]: cf event ${event.take(32)}" }
                // The solve's only input on a WebView with no isolated world to poll from. It
                // ignores this while a probe is watching, so the two never both drive it.
                val armed = solve.get()
                armed?.report(event)
                // RK <--
                when (event) {
                    // The challenge cannot be solved non-interactively, abort.
                    // RK: only while the solver is off; armed, the checkbox is what it presses.
                    "interactiveBegin" -> if (armed == null) latch.countDown()
                    "fail" -> {
                        challengeFailed = true
                        // RK --> an armed solve that has gone interactive keeps going, because
                        //     Cloudflare reissues after a failed round often enough that pressing
                        //     through pays. One still watching has pressed nothing to press through.
                        if (armed == null) {
                            latch.countDown()
                        } else {
                            // Queued behind the solve rather than read here, so an interactiveBegin
                            // already in flight is what decides the phase.
                            armed.post(0L) {
                                if (armed.phase == TurnstileSolver.Solve.Phase.Watching) latch.countDown()
                            }
                        }
                        // RK <--
                    }
                }
            }

            if (useIsolatedWorld) {
                // An isolated world keeps the bridge out of the page's reach
                val world = WebViewCompat.getExecutionWorld(webview, "mihon")
                val origins = setOf(origin) // RK: the challenged page's origin, custom port included
                WebViewCompat.addWebMessageListener(webview, "mihon", origins, world) { _, message, _, isMainFrame, _ ->
                    if (isMainFrame) message.data?.let(::onChallengeEvent)
                }
                listenerScriptHandler = WebViewCompat.addJavaScriptOnEvent(
                    webview,
                    listenerScript,
                    WebViewCompat.INJECTION_EVENT_DOCUMENT_START,
                    origins,
                    world,
                )
            } else {
                webview.addJavascriptInterface(
                    object {
                        // RK: WebView calls this on its JavaBridge thread, so the event is handled on the main
                        //     thread, as the isolated-world listener's is, where onPageFinished reads what it sets.
                        @Suppress("unused")
                        @JavascriptInterface
                        fun postMessage(event: String) = executor.execute { onChallengeEvent(event) }
                    },
                    "mihon",
                )
            }

            // RK: arming has to precede the load, since an injected script only reaches documents
            //     created after it is registered.
            if (solverWanted) {
                val armed = TurnstileSolver.attach(
                    webView = webview,
                    host = challengeHost,
                    origin = origin,
                    backgroundEnabled = networkPreferences.enableTurnstileBackgroundSolver.get(),
                    // Arming suppresses the interactive and failed aborts below, so the solve owns
                    // giving up on its own path; without this the request waits out the full latch.
                    // Reports whether there was still a wait to release, so a timer that fires after
                    // the request was served some other way stays quiet.
                    onGiveUp = {
                        val waiting = latch.count > 0L
                        if (waiting) latch.countDown()
                        waiting
                    },
                ) {
                    // The retry needs the clearance cookie, and it lands after the challenge page
                    // goes, so a solve is only accepted once both have happened.
                    isCleared(challengeUrl, originalClearance).also { accepted ->
                        if (accepted) {
                            cloudflareBypassed = true
                            latch.countDown()
                        }
                    }
                }
                solve.set(armed)
                if (armed == null) {
                    logcat {
                        "Turnstile[$challengeHost]: not armed; there is no window and the " +
                            "background switch is off"
                    }
                }
            }

            webview.webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView, url: String) {
                    // RK: the challenged page, not the request URL. With the solver running, a fresh
                    //     cf_clearance is not proof of anything: Cloudflare hands one out on a challenge
                    //     it has not accepted, and the solver reports when it is actually passed instead.
                    if (solve.get() == null && !challengeFailed && isCleared(challengeUrl, originalClearance)) {
                        cloudflareBypassed = true
                        latch.countDown()
                    }

                    if (url == origRequestUrl) { // RK: challengeUrl is the HttpUrl here
                        if (!challengeFound) {
                            // The first request didn't return the challenge, abort.
                            latch.countDown()
                        } else if (!useIsolatedWorld) {
                            view.evaluateJavascript(listenerScript, null)
                        }
                    }
                }

                override fun onReceivedHttpError(
                    view: WebView?,
                    request: WebResourceRequest?,
                    errorResponse: WebResourceResponse?,
                ) {
                    if (request?.isForMainFrame == true) {
                        if (errorResponse?.responseHeaders["cf-mitigated"] == "challenge") {
                            // Found the Cloudflare challenge page.
                            challengeFound = true
                        } else {
                            // Unlock thread, the challenge wasn't found.
                            latch.countDown()
                        }
                    }
                }

                override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                    // Not handling it kills the app, failing the bypass is enough
                    logcat(LogPriority.ERROR) {
                        "WebView renderer gone during Cloudflare bypass: crashed=${detail.didCrash()}, " +
                            "priority=${detail.rendererPriorityAtExit()}" // RK: no url
                    }
                    isRenderProcessGone = true
                    solve.get()?.cancel() // RK: the solve's timers would press keys on a dead page
                    latch.countDown()
                    return true
                }
            }

            webview.loadUrl(origRequestUrl, headers) // RK
        }

        // RK -->
        executor.execute {
            if (latch.count == 0L) return@execute
            val opened = webViewStep {
                val view = createWebView(originalRequest)
                webview = view
                openPage(view)
            }
            if (!opened) latch.countDown()
        }
        // RK <--

        // RK: the wait is wrapped so the WebView is torn down even if this thread is interrupted
        //     out of it, since an attached WebView left running keeps a probe ticking on the page.
        try {
            latch.awaitFor30Seconds()

            // RK: a solve the WebView performed but never reported still leaves its clearance in
            //     the jar, so ask the jar before giving up. Gated on the solve having reached
            //     Verified, because a clearance on its own proves nothing: Cloudflare issues one on
            //     a round it refused, and trusting it turns a failure into a 403 with no Open in WebView.
            if (!cloudflareBypassed && solve.get()?.phase == TurnstileSolver.Solve.Phase.Verified) {
                if (isCleared(challengeUrl, originalClearance)) {
                    cloudflareBypassed = true
                    logcat { "Turnstile[$challengeHost]: cleared without a report, retrying" }
                }
            }
        } finally {
            val bypassed = cloudflareBypassed
            executor.execute {
                // RK --> Release each resource even if the WebView provider rejects a previous step.
                webview?.run {
                    webViewStep { solve.get()?.cancel() }
                    webViewStep { TurnstileSolver.detach(this) }
                    if (!isRenderProcessGone) {
                        webViewStep {
                            if (!bypassed && isOutdated()) {
                                context.toast(MR.strings.information_webview_outdated, Toast.LENGTH_LONG)
                            }
                        }
                        webViewStep {
                            if (useIsolatedWorld) {
                                WebViewCompat.removeWebMessageListener(
                                    this,
                                    WebViewCompat.getExecutionWorld(this, "mihon"),
                                    "mihon",
                                )
                            } else {
                                removeJavascriptInterface("mihon")
                            }
                        }
                        webViewStep { listenerScriptHandler?.remove() }
                        webViewStep { stopLoading() }
                    }
                    webViewStep { destroy() }
                }
                // RK <--
            }
        } // RK: closes the try/finally around the wait

        // Throw exception if we failed to bypass Cloudflare
        if (!cloudflareBypassed) {
            // A clearance from a failed challenge would only be rejected again
            clearClearance(originalRequest.url, challengeUrl) // RK: the challenge host too, after a redirect
            throw CloudflareBypassException()
        }
    }

    // RK --> A provider can disappear between probing its features and opening or closing a view.
    private inline fun webViewStep(action: () -> Unit): Boolean {
        try {
            action()
            return true
        } catch (e: Exception) {
            logcat(LogPriority.WARN) { "WebView lifecycle failure ${e.failureDetails()}" }
        } catch (e: LinkageError) {
            logcat(LogPriority.WARN) { "WebView provider unavailable ${e.failureDetails()}" }
        }
        return false
    }
    // RK <--
}

// RK: origin() is webViewFetchOrigin in WebViewFetch.kt, shared with the WebView fetch

private val SERVER_CHECK = arrayOf("cloudflare-nginx", "cloudflare")
private val COOKIE_NAMES = listOf("cf_clearance")

// RK: shouldIntercept's rule, read by the WebView fetch too, on headers as a browser reports them:
//     names in any case, matched and read last-wins as OkHttp's own header() reads them.
internal fun isCloudflareChallenge(headers: Iterable<Pair<String, String>>): Boolean {
    fun header(name: String) = headers.lastOrNull { it.first.equals(name, ignoreCase = true) }?.second
    return header("cf-mitigated") == "challenge" && header("Server") in SERVER_CHECK
}

// RK: blockedUrl, for a solve on another page than the request's own.
private class CloudflareBypassException(val blockedUrl: HttpUrl? = null) : Exception()

// RK: thrown when the bypass gives up, carrying the URL the challenge blocked.
class CloudflareBypassIOException(
    message: String?,
    val url: String,
    cause: Throwable?,
) : IOException(message, cause)

// RK: the failure can arrive wrapped by a source, so walk the cause chain for the blocked URL.
fun Throwable.cloudflareBlockedUrl(): String? =
    generateSequence(this, Throwable::cause)
        .filterIsInstance<CloudflareBypassIOException>()
        .firstOrNull()
        ?.url
