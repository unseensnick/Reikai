package eu.kanade.tachiyomi.network.interceptor

import android.os.Handler
import android.os.Looper
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.webkit.WebViewFeature
import eu.kanade.tachiyomi.network.AndroidCookieJar
import eu.kanade.tachiyomi.network.NetworkPreferences
import eu.kanade.tachiyomi.util.system.WebViewUtil
import eu.kanade.tachiyomi.util.system.isOutdated
import eu.kanade.tachiyomi.util.system.toast
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.slot
import io.mockk.spyk
import io.mockk.unmockkAll
import io.mockk.verify
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.MediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.BufferedSource
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicReferenceArray
import kotlin.concurrent.thread

/**
 * [CloudflareInterceptor.intercept] driven through the real method, with the WebView half faked
 * by name, since it needs a device: the per-host lock, and the page a failed solve offers to open. Real
 * threads stay: the interceptor is synchronous and its per-host lock blocks, which no virtual clock reaches.
 */
class CloudflareInterceptorTest {

    @Volatile
    private var clearance: String? = null
    private val solves = AtomicInteger()
    private val missedMeeting = AtomicBoolean(false)
    private val strandedCaller = AtomicBoolean(false)
    private val clearedAt = CopyOnWriteArrayList<HttpUrl>()
    private lateinit var interceptor: CloudflareInterceptor

    @BeforeEach
    fun setUp() {
        mockkStatic(ContextCompat::class)
        every { ContextCompat.getMainExecutor(any()) } returns Executor { it.run() }
        mockkStatic(Looper::class)
        every { Looper.getMainLooper() } returns mockk()
        mockkConstructor(Handler::class)
        mockkObject(WebViewUtil)
        every { WebViewUtil.supportsWebView(any()) } returns true

        val jar = mockk<AndroidCookieJar>()
        every { jar.get(any()) } answers {
            val url = firstArg<HttpUrl>()
            listOfNotNull(clearance?.let { Cookie.Builder().name("cf_clearance").value(it).domain(url.host).build() })
        }
        every { jar.remove(any(), any(), any()) } answers {
            clearedAt += firstArg<HttpUrl>()
            clearance = null
            1
        }
        interceptor = spyk(
            CloudflareInterceptor(
                mockk(relaxed = true),
                jar,
                mockk(relaxed = true),
                { "ua" },
                mockk<NetworkPreferences>(relaxed = true) { every { flareSolverrUrl.get() } returns "" },
                // Not in use, so a failed solve falls to the WebView fetch rather than the server.
                mockk { every { handles(any()) } returns false },
            ),
            recordPrivateCalls = true,
        )
    }

    // A meeting that timed out let the requests run one by one, which never reaches the dedup.
    @AfterEach
    fun tearDown() {
        unmockkAll()
        missedMeeting.get() shouldBe false
        strandedCaller.get() shouldBe false
    }

    private fun solveWith(block: () -> Unit) {
        every { interceptor["solve"](any<Interceptor.Chain>(), any<Request>(), any<Response>()) } answers {
            solves.incrementAndGet()
            block()
            null
        }
    }

    private fun chain(url: String, server: (Request) -> Response = ::server): Interceptor.Chain {
        val request = Request.Builder().url(url).build()
        return mockk {
            every { request() } returns request
            every { proceed(any()) } answers { server(firstArg()) }
            every { cookieJar } returns CookieJar.NO_COOKIES
        }
    }

    // Challenges every request until the host holds a clearance.
    private fun server(request: Request): Response = if (clearance == null) challenge(request) else ok(request)

    private fun challenge(request: Request): Response = Response.Builder()
        .request(request)
        .protocol(Protocol.HTTP_1_1)
        .code(403)
        .message("Forbidden")
        .header("cf-mitigated", "challenge")
        .header("Server", "cloudflare")
        .body("".toResponseBody())
        .build()

    private fun runBounded(block: () -> Response): Response? {
        val result = AtomicReference<Response?>()
        val worker = thread(isDaemon = true) { result.set(block()) }
        worker.join(TimeUnit.SECONDS.toMillis(5))
        return result.get()
    }

    @Test
    fun `a challenged request made from within another to the same host does not wait on itself`() {
        solveWith { clearance = "solved" }
        // The outer request is answered only after a nested one to the same host, as an extension's
        // token refresh is, and that nested one is challenged.
        val outer = chain("https://site.example/page") { request ->
            interceptor.intercept(chain("https://site.example/token")).close()
            server(request)
        }

        runBounded { interceptor.intercept(outer) }?.code shouldBe 200
    }

    @Test
    fun `concurrent challenges on one host are solved once`() {
        val respond = allChallenged(8, ::server)
        solveWith { clearance = "solved" }

        val _ = runAll(8) { interceptor.intercept(chain("https://site.example/page/$it", respond)).close() }

        solves.get() shouldBe 1
    }

    @Test
    fun `a failed solve releases the host for the next request`() {
        setFetcher(challengedFetcher())
        val failures = AtomicInteger()
        every { interceptor["resolveWithWebView"](any<Request>(), any<HttpUrl>(), any<String>()) } answers {
            if (failures.getAndIncrement() == 0) throw bypassFailure()
            clearance = "solved"
            Unit
        }
        val _ = runCatching { interceptor.intercept(chain("https://site.example/a")) }

        runBounded { interceptor.intercept(chain("https://site.example/b")) }?.code shouldBe 200
    }

    @Test
    fun `requests queued behind a failed solve fail with it rather than solve again`() {
        setFetcher(challengedFetcher())
        failWebViewSolve()
        val respond = allChallenged(4, ::server)

        val results = runAll(4) { interceptor.intercept(chain("https://site.example/page/$it", respond)).close() }

        solves.get() shouldBe 1
        results.shouldAllFailTheBypass()
    }

    @Test
    fun `a GET queued behind a failed solve of a POST the server cannot carry is answered by the server`() {
        setFetcher(challengedFetcher())
        val postSolving = CountDownLatch(1)
        setServer(
            mockk {
                every { handles(any()) } answers { firstArg<Request>().method == "GET" }
                // The GET's first look at the server's route, before its write lock: held until the POST's solve
                // holds that lock, so the GET queues behind it with the failure still ahead of it.
                every { shouldSkipWebView(any()) } answers {
                    if (!postSolving.await(5, TimeUnit.SECONDS)) missedMeeting.set(true)
                    false
                }
                every { markWebViewUnsolvable(any()) } returns Unit
                every { resolve(any(), any()) } answers { ok(firstArg()) }
            },
        )
        every { interceptor["resolveWithWebView"](any<Request>(), any<HttpUrl>(), any<String>()) } answers {
            postSolving.countDown()
            throw bypassFailure()
        }
        val respond = allChallenged(2, ::server)
        val post = Request.Builder().url("https://site.example/api/search").post("q=x".toRequestBody()).build()
        val postChain = mockk<Interceptor.Chain> {
            every { request() } returns post
            every { proceed(any()) } answers { respond(firstArg()) }
            every { cookieJar } returns CookieJar.NO_COOKIES
        }

        val results = runAll(2) {
            interceptor.intercept(if (it == 0) postChain else chain("https://site.example/page", respond))
        }

        results[1]?.getOrNull()?.code shouldBe 200
    }

    @Test
    fun `WebView fetches queued behind a failed solve of the site they were sent to do not solve it again`() {
        val arrived = CountDownLatch(4)
        // The mirror's pages are fetched in the WebView, which lands on the main site's challenge. Every fetch
        // has landed before any solve starts, so each queues on the main site's lock.
        setFetcher(
            mockk {
                every { serves(any()) } returns true
                every { fetch(any(), any()) } answers {
                    arrived.countDown()
                    if (!arrived.await(5, TimeUnit.SECONDS)) missedMeeting.set(true)
                    WebViewFetcher.Outcome.Served(
                        challenge(secondArg<Request>().newBuilder().url("https://main.example/").build()),
                    )
                }
            },
        )
        failWebViewSolve()

        val results = runAll(4) { interceptor.intercept(chain("https://mirror.example/page/$it")).close() }

        solves.get() shouldBe 1
        results.shouldAllFailTheBypass()
    }

    @Test
    fun `a challenge event from the page-world bridge is handled on the main thread`() {
        val main = Executors.newSingleThreadExecutor { Thread(it, "main").apply { isDaemon = true } }
        CloudflareInterceptor::class.java.getDeclaredField("executor").apply { isAccessible = true }
            .set(interceptor, main)
        mockkStatic(WebViewFeature::class)
        every { WebViewFeature.isFeatureSupported(any()) } returns false
        val bridge = CompletableFuture<Any>()
        // Loaded once the WebView is set up, the solve armed included.
        val loaded = CompletableFuture<Unit>()
        val webView = mockk<WebView>(relaxed = true) {
            every { addJavascriptInterface(any(), any()) } answers { bridge.complete(firstArg()) }
            every { loadUrl(any(), any()) } answers { loaded.complete(Unit) }
        }
        every { interceptor.createWebView(any()) } returns webView
        // Armed, so every event reaches the solve's report, which shows the thread it was handled on.
        val reportedOn = CompletableFuture<String>()
        val armed = mockk<TurnstileSolver.Solve>(relaxed = true) {
            every { report(any()) } answers { reportedOn.complete(Thread.currentThread().name) }
        }
        mockkObject(TurnstileSolver)
        every { TurnstileSolver.attach(any(), any(), any(), any(), any(), any()) } returns armed
        val prefs = CloudflareInterceptor::class.java.getDeclaredField("networkPreferences")
            .apply { isAccessible = true }.get(interceptor) as NetworkPreferences
        every { prefs.enableTurnstileSolver.get() } returns true
        every { prefs.enableTurnstileBackgroundSolver.get() } returns false
        val resolve = CloudflareInterceptor::class.java.declaredMethods.first { it.name == "resolveWithWebView" }
            .apply { isAccessible = true }
        val url = "https://site.example/page".toHttpUrl()
        val solving = thread(isDaemon = true) {
            val _ = runCatching { resolve.invoke(interceptor, Request.Builder().url(url).build(), url, null) }
        }

        // This test thread stands in for WebView's JavaBridge thread.
        loaded.get(5, TimeUnit.SECONDS)
        val page = bridge.get()
        page.javaClass.getMethod("postMessage", String::class.java).invoke(page, "interactiveBegin")
        val thread = reportedOn.get(5, TimeUnit.SECONDS)
        solving.interrupt()
        solving.join(TimeUnit.SECONDS.toMillis(5))
        main.shutdownNow()

        thread shouldBe "main"
    }

    private fun failingPage(): WebView {
        mockkStatic(WebViewFeature::class)
        every { WebViewFeature.isFeatureSupported(any()) } returns false
        val prefs = CloudflareInterceptor::class.java.getDeclaredField("networkPreferences")
            .apply { isAccessible = true }.get(interceptor) as NetworkPreferences
        every { prefs.enableTurnstileSolver.get() } returns false
        val client = slot<WebViewClient>()
        val view = mockk<WebView>(relaxed = true)
        every { view.webViewClient = capture(client) } returns Unit
        every { view.loadUrl(any(), any()) } answers { client.captured.onPageFinished(view, firstArg()) }
        every { interceptor.createWebView(any()) } returns view
        setFetcher(challengedFetcher())
        return view
    }

    private fun failedRequest() {
        val page = "https://site.example/page"
        val failure = runCatching { interceptor.intercept(chain(page)) }.exceptionOrNull()
        if (failure != null && failure.cloudflareBlockedUrl() == null) throw failure
        failure?.cloudflareBlockedUrl() shouldBe page
    }

    @Test
    fun `a WebView that fails during setup still closes and reports a failed request`() {
        val view = failingPage()
        every { view.loadUrl(any(), any()) } throws IllegalStateException("setup")
        failedRequest()
        verify(exactly = 1) { view.destroy() }
    }

    @Test
    fun `a failed WebView cleanup step does not skip destruction`() {
        val view = failingPage()
        every { view.stopLoading() } throws IllegalStateException("closing")
        failedRequest()
        verify(exactly = 1) { view.destroy() }
    }

    @Test
    fun `outdated WebView warning runs once when the queued main thread cleanup runs`() {
        val view = failingPage()
        mockkStatic(WebView::isOutdated)
        every { view.isOutdated() } returns true
        mockkStatic("eu.kanade.tachiyomi.util.system.ToastExtensionsKt")
        val shown = AtomicInteger()
        every {
            any<android.content.Context>().toast(any<dev.icerock.moko.resources.StringResource>(), Toast.LENGTH_LONG)
        } answers {
            shown.incrementAndGet()
            mockk()
        }
        val calls = AtomicInteger()
        val pending = ArrayDeque<Runnable>()
        CloudflareInterceptor::class.java.getDeclaredField("executor").apply { isAccessible = true }
            .set(interceptor, Executor { if (calls.getAndIncrement() == 0) it.run() else pending.add(it) })
        failedRequest()
        shown.get() shouldBe 0
        pending.removeFirst().run()
        shown.get() shouldBe 1
        verify(exactly = 1) { view.destroy() }
    }

    private fun setFetcher(fetcher: WebViewFetcher) {
        CloudflareInterceptor::class.java.getDeclaredField("webViewFetcher").apply { isAccessible = true }
            .set(interceptor, fetcher)
    }

    // The WebView fetch a failed solve falls back to is challenged too, so the solve gives up.
    private fun challengedFetcher(): WebViewFetcher = mockk {
        every { serves(any()) } returns false
        every { fetch(any(), any()) } returns WebViewFetcher.Outcome.Challenged
    }

    private fun bypassFailure(): Throwable =
        Class.forName("eu.kanade.tachiyomi.network.interceptor.CloudflareBypassException")
            .getDeclaredConstructor(HttpUrl::class.java).apply { isAccessible = true }
            .newInstance(null) as Throwable

    // Every WebView solve gives up, as one that times out does.
    private fun failWebViewSolve() {
        every { interceptor["resolveWithWebView"](any<Request>(), any<HttpUrl>(), any<String>()) } answers {
            solves.incrementAndGet()
            throw bypassFailure()
        }
    }

    private fun blockedUrl(
        request: Request,
        // Neither route answers by default: the WebView solve fails and the WebView fetch is challenged too.
        fetcher: WebViewFetcher = mockk {
            every { serves(any()) } returns false
            every { fetch(any(), any()) } returns WebViewFetcher.Outcome.Challenged
        },
        respond: (Request) -> Response = ::server,
    ): String? {
        CloudflareInterceptor::class.java.getDeclaredField("webViewFetcher").apply { isAccessible = true }
            .set(interceptor, fetcher)
        failWebViewSolve()
        val chain = mockk<Interceptor.Chain> {
            every { request() } returns request
            every { proceed(any()) } answers { respond(firstArg()) }
        }
        return runCatching { interceptor.intercept(chain) }.exceptionOrNull()?.cloudflareBlockedUrl()
    }

    @Test
    fun `a challenged POST that cannot be solved offers the site root to open`() {
        val search = Request.Builder().url("https://site.example/api/search?q=x").post("q=x".toRequestBody()).build()

        blockedUrl(search) shouldBe "https://site.example/"
    }

    /** Byparr would send it as a GET and that page would come back as the POST's answer. */
    @Test
    fun `a POST the server cannot carry stays with the WebView, even on a host the server solves`() {
        val server = mockk<FlareSolverrClient> {
            every { handles(any()) } returns false
            every { shouldSkipWebView(any()) } returns true
        }
        CloudflareInterceptor::class.java.getDeclaredField("flareSolverr").apply { isAccessible = true }
            .set(interceptor, server)
        val search = Request.Builder().url("https://site.example/api/search?q=x").post("q=x".toRequestBody()).build()

        blockedUrl(search) shouldBe "https://site.example/"
    }

    @Test
    fun `a POST redirected to a challenged GET offers the page the solve ran on`() {
        val login = Request.Builder().url("https://site.example/api/login").post("q=x".toRequestBody()).build()
        // What a 303 leaves: the challenge arrives on the GET the POST was sent on to.
        val landed = Request.Builder().url("https://site.example/account?tab=1").build()

        blockedUrl(login) { server(landed) } shouldBe "https://site.example/account?tab=1"
    }

    // OkHttp drops Authorization on a redirect to another host; the WebView must not put it back.
    @Test
    fun `a solve after a redirect to another host loads without the first host's sign-in`() {
        val signedIn = Request.Builder().url("https://api.a.example/feed").header("Authorization", "Bearer t").build()
        val landed = Request.Builder().url("https://b.example/feed").build()
        val loaded = AtomicReference<Request>()
        every { interceptor["resolveWithWebView"](any<Request>(), any<HttpUrl>(), any<String>()) } answers {
            loaded.set(firstArg())
            clearance = "solved"
        }
        val chain = mockk<Interceptor.Chain> {
            every { request() } returns signedIn
            every { proceed(any()) } answers { if (clearance == null) challenge(landed) else ok(firstArg()) }
            every { cookieJar } returns CookieJar.NO_COOKIES
        }

        val _ = runBounded { interceptor.intercept(chain) }

        loaded.get().shouldNotBeNull().header("Authorization") shouldBe null
    }

    private fun setServer(server: FlareSolverrClient) {
        CloudflareInterceptor::class.java.getDeclaredField("flareSolverr").apply { isAccessible = true }
            .set(interceptor, server)
    }

    private fun ok(request: Request): Response = Response.Builder()
        .request(request)
        .protocol(Protocol.HTTP_1_1)
        .code(200)
        .message("OK")
        .body("".toResponseBody())
        .build()

    // Every one of [count] requests is challenged before any solve starts, so each has to pass the
    // dedup check. They meet inside their first response, while the host's read lock still lets them
    // all in; a solve waiting for them instead holds the write lock that keeps them out.
    private fun allChallenged(count: Int, respond: (Request) -> Response): (Request) -> Response {
        val arrived = CountDownLatch(count)
        return { request ->
            arrived.countDown()
            if (!arrived.await(5, TimeUnit.SECONDS)) missedMeeting.set(true)
            respond(request)
        }
    }

    // Each caller's outcome by index. One still blocked after the join fails the test in tearDown.
    private fun <T> runAll(count: Int, call: (Int) -> T): List<Result<T>?> {
        val start = CountDownLatch(1)
        val results = AtomicReferenceArray<Result<T>?>(count)
        val workers = List(count) {
            thread(isDaemon = true) {
                start.await()
                results.set(it, runCatching { call(it) })
            }
        }
        start.countDown()
        workers.forEach { it.join(TimeUnit.SECONDS.toMillis(5)) }
        if (workers.any { it.isAlive }) strandedCaller.set(true)
        return List(count) { results.get(it) }
    }

    // Every caller got the bypass failure a solve that gives up throws, not some other error.
    private fun List<Result<*>?>.shouldAllFailTheBypass() = forEach { result ->
        result?.exceptionOrNull().shouldBeInstanceOf<CloudflareBypassIOException>()
    }

    @Test
    fun `requests to a host the server already answers are fetched side by side`() {
        val inside = CountDownLatch(2)
        val release = CountDownLatch(1)
        setServer(
            mockk {
                every { handles(any()) } returns true
                every { shouldSkipWebView(any()) } returns true
                every { resolve(any(), any()) } answers {
                    inside.countDown()
                    release.await(5, TimeUnit.SECONDS)
                    ok(firstArg())
                }
            },
        )
        val workers = List(2) { thread(isDaemon = true) { interceptor.intercept(chain("https://site.example/$it")) } }

        val bothInside = inside.await(2, TimeUnit.SECONDS)
        release.countDown()
        workers.forEach { it.join(TimeUnit.SECONDS.toMillis(5)) }

        bothInside shouldBe true
    }

    @Test
    fun `requests queued behind a solve that left the host to the server are answered by it`() {
        val served = AtomicInteger()
        val marked = AtomicBoolean()
        setServer(
            mockk {
                every { handles(any()) } returns true
                every { shouldSkipWebView(any()) } answers { marked.get() }
                every { resolve(any(), any()) } answers {
                    served.incrementAndGet()
                    ok(firstArg())
                }
            },
        )
        // A host on Cloudflare's stricter tier challenges a replayed clearance, so it keeps challenging after the
        // server's solve. That solve saves its cookies, a fresh cf_clearance among them, which a sibling would
        // otherwise take for a clearance it can replay.
        val respond = allChallenged(4, ::challenge)
        solveWith {
            clearance = "from the server"
            marked.set(true)
        }

        val _ = runAll(4) { interceptor.intercept(chain("https://site.example/page/$it", respond)).close() }

        served.get() shouldBe 3
    }

    @Test
    fun `a host a sibling leaves to the server while the request is being routed is answered by the server`() {
        val served = AtomicInteger()
        setServer(
            mockk {
                every { handles(any()) } returns true
                // The sibling's solve marks the host between the request's first look and its next.
                every { shouldSkipWebView(any()) } returnsMany listOf(false, true)
                every { resolve(any(), any()) } answers {
                    served.incrementAndGet()
                    ok(firstArg())
                }
            },
        )
        CloudflareInterceptor::class.java.getDeclaredField("webViewFetcher").apply { isAccessible = true }
            .set(
                interceptor,
                mockk<WebViewFetcher> {
                    every { serves(any()) } returns false
                    every { fetch(any(), any()) } answers { WebViewFetcher.Outcome.Served(ok(secondArg())) }
                },
            )

        val _ = runBounded { interceptor.intercept(chain("https://site.example/page", ::challenge)) }

        served.get() shouldBe 1
    }

    // A jar holding a clearance per host, so one site's solve leaves another's challenged.
    private fun clearancesPerHost(): ConcurrentHashMap<String, String> {
        val clearances = ConcurrentHashMap<String, String>()
        val jar = mockk<AndroidCookieJar>()
        every { jar.get(any()) } answers {
            val url = firstArg<HttpUrl>()
            listOfNotNull(
                clearances[url.host]?.let { Cookie.Builder().name("cf_clearance").value(it).domain(url.host).build() },
            )
        }
        every { jar.remove(any(), any(), any()) } answers {
            clearances.remove(firstArg<HttpUrl>().host)
            1
        }
        CloudflareInterceptor::class.java.getDeclaredField("cookieManager").apply { isAccessible = true }
            .set(interceptor, jar)
        return clearances
    }

    @Test
    fun `a challenge a WebView fetch was redirected into is solved once`() {
        val clearances = clearancesPerHost()
        val fetched = CountDownLatch(4)
        // The mirror's pages are fetched in the WebView, which lands on the main site, challenged until cleared.
        val fetcher = mockk<WebViewFetcher> {
            every { serves(any()) } returns true
            every { fetch(any(), any()) } answers {
                val landed = secondArg<Request>().newBuilder().url("https://main.example/").build()
                fetched.countDown()
                WebViewFetcher.Outcome.Served(if (clearances["main.example"] == null) server(landed) else ok(landed))
            }
        }
        CloudflareInterceptor::class.java.getDeclaredField("webViewFetcher").apply { isAccessible = true }
            .set(interceptor, fetcher)
        every { interceptor["resolveWithWebView"](any<Request>(), any<HttpUrl>(), any<String>()) } answers {
            solves.incrementAndGet()
            fetched.await(1, TimeUnit.SECONDS)
            clearances["main.example"] = "solved"
            Unit
        }
        val respond = { request: Request -> if (request.url.host == "main.example") ok(request) else server(request) }

        val _ = runAll(4) { interceptor.intercept(chain("https://mirror.example/page/$it", respond)).close() }

        solves.get() shouldBe 1
    }

    @Test
    fun `a WebView fetch challenged before a sibling's solve and returning after it is not solved again`() {
        val clearances = clearancesPerHost()
        val started = CountDownLatch(2)
        val solved = CountDownLatch(1)
        val calls = AtomicInteger()
        // Both fetches land on the main site before it is cleared; the second returns only once the first
        // request's solve has finished, as a slow thread does.
        val fetcher = mockk<WebViewFetcher> {
            every { serves(any()) } returns true
            every { fetch(any(), any()) } answers {
                val late = calls.incrementAndGet() == 2
                val landed = secondArg<Request>().newBuilder().url("https://main.example/").build()
                val response = if (clearances["main.example"] == null) server(landed) else ok(landed)
                started.countDown()
                if (late) solved.await(5, TimeUnit.SECONDS)
                WebViewFetcher.Outcome.Served(response)
            }
        }
        CloudflareInterceptor::class.java.getDeclaredField("webViewFetcher").apply { isAccessible = true }
            .set(interceptor, fetcher)
        every { interceptor["resolveWithWebView"](any<Request>(), any<HttpUrl>(), any<String>()) } answers {
            solves.incrementAndGet()
            started.await(5, TimeUnit.SECONDS)
            clearances["main.example"] = "solved"
            solved.countDown()
            Unit
        }
        val respond = { request: Request -> if (request.url.host == "main.example") ok(request) else server(request) }

        val _ = runAll(2) { interceptor.intercept(chain("https://mirror.example/page/$it", respond)).close() }

        solves.get() shouldBe 1
    }

    @Test
    fun `a WebView fetch challenged before a direct solve of its landing site is not solved again`() {
        val clearances = clearancesPerHost()
        val started = CountDownLatch(1)
        val solved = CountDownLatch(1)
        // Only the mirror is fetched in a WebView; the main site is asked for directly and solved there, while
        // the mirror's fetch, which landed on the main site before that, is still out.
        val fetcher = mockk<WebViewFetcher> {
            every { serves(any()) } answers { firstArg<Request>().url.host == "mirror.example" }
            every { fetch(any(), any()) } answers {
                val landed = secondArg<Request>().newBuilder().url("https://main.example/").build()
                val response = if (clearances["main.example"] == null) server(landed) else ok(landed)
                started.countDown()
                solved.await(5, TimeUnit.SECONDS)
                WebViewFetcher.Outcome.Served(response)
            }
        }
        CloudflareInterceptor::class.java.getDeclaredField("webViewFetcher").apply { isAccessible = true }
            .set(interceptor, fetcher)
        every { interceptor["resolveWithWebView"](any<Request>(), any<HttpUrl>(), any<String>()) } answers {
            solves.incrementAndGet()
            started.await(5, TimeUnit.SECONDS)
            clearances["main.example"] = "solved"
            solved.countDown()
            Unit
        }
        val respond = { request: Request ->
            if (request.url.host == "main.example" &&
                clearances["main.example"] != null
            ) {
                ok(request)
            } else {
                server(request)
            }
        }

        val _ = runAll(2) {
            val url = if (it == 0) "https://main.example/page" else "https://mirror.example/page"
            interceptor.intercept(chain(url, respond)).close()
        }

        solves.get() shouldBe 1
    }

    @Test
    fun `a challenge served after a redirect to another site is solved once`() {
        val clearances = clearancesPerHost()
        // The mirror redirects every request to the main site, which challenges until it is cleared.
        val redirecting = allChallenged(4) { request ->
            val landed = request.newBuilder().url("https://main.example${request.url.encodedPath}").build()
            if (clearances["main.example"] == null) server(landed) else ok(landed)
        }
        solveWith { clearances["main.example"] = "solved" }

        val _ = runAll(4) { interceptor.intercept(chain("https://mirror.example/page/$it", redirecting)).close() }

        solves.get() shouldBe 1
    }

    /** The clearance is a Secure cookie, which an http address of the same host never sees. */
    @Test
    fun `a challenge reached by a redirect to https clears the clearance held there`() {
        val upgrading = { request: Request -> server(request.newBuilder().url("https://site.example/page").build()) }
        every { interceptor["resolveWithWebView"](any<Request>(), any<HttpUrl>(), any<String>()) } answers {
            clearance = "solved"
            Unit
        }

        interceptor.intercept(chain("http://site.example/page", upgrading)).close()

        clearedAt.map { it.scheme } shouldContain "https"
    }

    @Test
    fun `a challenge two sites redirect to is solved once`() {
        val clearances = clearancesPerHost()
        val arrived = CountDownLatch(2)
        val solved = CountDownLatch(1)
        // Two mirrors, each its own host lock, redirect to the main site, which challenges until cleared. Both
        // are challenged before the solve, and the second returns only after it, so it reads the fresh clearance
        // as the one it was challenged under, outside any lock the solve held.
        val redirecting = { request: Request ->
            val landed = request.newBuilder().url("https://main.example${request.url.encodedPath}").build()
            val response = if (clearances["main.example"] == null) server(landed) else ok(landed)
            arrived.countDown()
            arrived.await(5, TimeUnit.SECONDS)
            if (request.url.host == "mirror-1.example") solved.await(5, TimeUnit.SECONDS)
            response
        }
        // The WebView alone is faked: the real solve numbers itself (markSolved), which is what tells the late
        // mirror the clearance it read is a sibling's.
        every { interceptor["resolveWithWebView"](any<Request>(), any<HttpUrl>(), any<String>()) } answers {
            solves.incrementAndGet()
            clearances["main.example"] = "solved"
            solved.countDown()
            Unit
        }

        val _ = runAll(2) { interceptor.intercept(chain("https://mirror-$it.example/page", redirecting)).close() }

        solves.get() shouldBe 1
    }

    @Test
    fun `a request redirected into a challenge a direct solve then clears is not solved again`() {
        val clearances = clearancesPerHost()
        val solved = CountDownLatch(1)
        // The mirror's request lands on the main site challenged, and only returns once a direct request to the
        // main site has solved it, so the clearance it then reads is the fresh one.
        val respond = { request: Request ->
            when {
                request.url.host == "mirror.example" -> {
                    val landed = request.newBuilder().url("https://main.example/").build()
                    if (solved.count == 0L) {
                        ok(landed)
                    } else {
                        solved.await(5, TimeUnit.SECONDS)
                        challenge(landed)
                    }
                }
                clearances["main.example"] != null -> ok(request)
                else -> server(request)
            }
        }
        every { interceptor["resolveWithWebView"](any<Request>(), any<HttpUrl>(), any<String>()) } answers {
            solves.incrementAndGet()
            clearances["main.example"] = "solved"
            solved.countDown()
            Unit
        }

        val _ = runAll(2) {
            val url = if (it == 0) "https://main.example/page" else "https://mirror.example/page"
            interceptor.intercept(chain(url, respond)).close()
        }

        solves.get() shouldBe 1
    }

    @Test
    fun `a challenged GET that cannot be solved offers the page itself to open`() {
        val page = Request.Builder().url("https://site.example/series/1?page=2").build()

        blockedUrl(page) shouldBe "https://site.example/series/1?page=2"
    }

    // The root a redirect lands on is often not challenged at all, so the page asked for is the one to open.
    @Test
    fun `a GET redirected into a challenge that cannot be solved offers the page asked for`() {
        val page = Request.Builder().url("https://site.example/series/1").build()
        val landed = Request.Builder().url("https://site.example/").build()

        blockedUrl(page) { server(landed) } shouldBe "https://site.example/series/1"
    }

    @Test
    fun `a WebView fetch sent to a challenge that cannot be solved offers the challenged page`() {
        val fetcher = mockk<WebViewFetcher> {
            every { serves(any()) } returns true
            every { fetch(any(), any()) } answers {
                WebViewFetcher.Outcome.Served(
                    challenge(secondArg<Request>().newBuilder().url("https://main.example/").build()),
                )
            }
            every { markServed(any()) } returns true
        }

        blockedUrl(Request.Builder().url("https://mirror.example/page").build(), fetcher = fetcher) shouldBe
            "https://main.example/"
    }

    @Test
    fun `a failed WebView solve hands the request to the server and leaves the host to it`() {
        val marked = mutableListOf<String>()
        setServer(
            mockk {
                every { handles(any()) } returns true
                every { shouldSkipWebView(any()) } returns false
                every { markWebViewUnsolvable(any()) } answers { marked += firstArg<String>() }
                every { resolve(any(), any()) } answers { ok(firstArg()) }
            },
        )
        failWebViewSolve()

        val code = runBounded { interceptor.intercept(chain("https://site.example/page")) }?.code

        (code to marked) shouldBe (200 to listOf("site.example"))
    }

    @Test
    fun `a WebView fetch on a served host can send its redirect to another site back through the chain`() {
        val fetcher = mockk<WebViewFetcher> {
            every { serves(any()) } returns true
            every { fetch(any(), any()) } answers {
                val hop = secondArg<Request>().newBuilder().url("https://cdn.example/page").build()
                WebViewFetcher.Outcome.Served(firstArg<Interceptor.Chain>().proceed(hop))
            }
        }
        CloudflareInterceptor::class.java.getDeclaredField("webViewFetcher").apply { isAccessible = true }
            .set(interceptor, fetcher)
        val bodyOpen = AtomicBoolean(false)
        val respond = { request: Request ->
            // As OkHttp's RealCall, which refuses a new exchange while the last response's body is open.
            check(!bodyOpen.get()) { "response body still open" }
            bodyOpen.set(true)
            val response = if (request.url.host == "cdn.example") ok(request) else challenge(request)
            response.newBuilder().body(closeTracked(bodyOpen)).build()
        }

        runBounded { interceptor.intercept(chain("https://site.example/page", respond)) }?.code shouldBe 200
    }

    private fun closeTracked(open: AtomicBoolean) = object : ResponseBody() {
        override fun contentType(): MediaType? = null
        override fun contentLength() = 0L
        override fun source(): BufferedSource = Buffer()
        override fun close() = open.set(false)
    }
}
