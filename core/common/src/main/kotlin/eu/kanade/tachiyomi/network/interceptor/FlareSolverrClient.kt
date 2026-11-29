package eu.kanade.tachiyomi.network.interceptor

import eu.kanade.tachiyomi.network.AndroidCookieJar
import eu.kanade.tachiyomi.network.NetworkPreferences
import eu.kanade.tachiyomi.network.cookiesSent
import eu.kanade.tachiyomi.network.jsonMime
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNames
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.okio.decodeFromBufferedSource
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import okhttp3.Call
import okhttp3.Connection
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.EventListener
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.utf8Size
import org.jsoup.Jsoup
import reikai.network.MAX_REPOSITORY_INDEX_BYTES
import reikai.network.RepositoryIndexTooLargeException
import reikai.network.capRepositorySolverEnvelope
import reikai.network.isRepositoryIndex
import tachiyomi.core.common.util.lang.withIOContext
import java.io.IOException
import java.io.InterruptedIOException
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

// How long a banner probe the server gave no answer to stands before the next one is sent.
private const val BANNER_RETRY_MS = 30_000L

/**
 * Resolves Cloudflare challenges via a self-hosted FlareSolverr proxy.
 *
 * Kept apart so the patch on Mihon's interceptor stays a small island: this class owns all
 * FlareSolverr internals (DTOs, the FS HTTP client, the shared session, cookie install, and
 * User-Agent pinning), while [CloudflareInterceptor] keeps the challenge detection and decides when
 * to delegate here. A fresh solve per host runs under [CloudflareInterceptor]'s per-host lock.
 */
class FlareSolverrClient(
    private val cookieManager: AndroidCookieJar,
    private val networkPreferences: NetworkPreferences,
) {

    internal val flareSolverrClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            // Above the 60s maxTimeout every command asks the server for, so the server has room to
            // report its own failure rather than the read expiring at the same moment and the failure
            // reading as an unreachable server. The 90s cap stays: the solve runs inside
            // NetworkHelper's client, whose own callTimeout is two minutes.
            .readTimeout(90, TimeUnit.SECONDS)
            .callTimeout(90, TimeUnit.SECONDS)
            // The API never redirects. One means the address is wrong, most often http behind a proxy
            // that forces https, and following it would drop the login and report a sign-in failure.
            .followRedirects(false)
            // Basic auth for a proxy in front of the server, applied here rather than at each call
            // so no request can be left out. Missing it on the banner probe alone would 401 that
            // probe, which latches [fsSessionsSupported] off for the rest of the run.
            .addInterceptor { chain ->
                val request = chain.request()
                val header = flareSolverrLoginFor(
                    request.url.toString(),
                    networkPreferences.flareSolverrUrl.get(),
                    networkPreferences.flareSolverrUsername.get(),
                    networkPreferences.flareSolverrPassword.get(),
                )
                chain.proceed(
                    if (header == null) request else request.newBuilder().header("Authorization", header).build(),
                )
            }
            .build()
    }

    private val json = Json { ignoreUnknownKeys = true }

    // Per-host User-Agent pin set when FlareSolverr solves a challenge. Subsequent requests to
    // that host must use this UA so the cf_clearance cookie (bound to it) keeps validating.
    private val fsPinByHost = ConcurrentHashMap<String, String>()

    // Hosts where WebView has failed and FlareSolverr has succeeded. Skip the wasted 30 s
    // WebView pre-attempt on subsequent requests within this app session.
    private val fsRequiredHosts: MutableSet<String> = ConcurrentHashMap.newKeySet()

    // Single shared FlareSolverr session ID. Lazily created on the first FS call and reused
    // across all subsequent calls so the FS browser keeps cf_clearance / __cf_bm in-memory
    // and most follow-up requests skip the JS challenge entirely.
    private val fsSessionLock = Any()

    @Volatile private var fsSessionId: String? = null

    // Byparr (a Camoufox-based FlareSolverr-compatible solver) is sessionless: it has no
    // sessions.create command and 500s on it. Once its banner says so, stop creating sessions and send
    // sessionless request.get / request.post until the address or the login changes.
    @Volatile private var fsSessionsSupported = true

    // The address and login a banner said "not FlareSolverr" under: a proxy 401 before the reader saved
    // their login says nothing once they have, and another address may be another server.
    @Volatile private var sessionlessUnder: String? = null

    // What the banner said, for the address and login it was read under. Only an answer the server gave
    // is kept: a probe that failed asks again after BANNER_RETRY_MS, or one outage would keep POSTs off it
    // until restart.
    @Volatile private var bannerUnder: Pair<String, Boolean>? = null

    // When a probe last got no answer, under the address and login it was sent to, so a server that is down
    // costs one probe per BANNER_RETRY_MS rather than one per POST to a pinned host.
    @Volatile private var bannerUnansweredAt: Pair<String, Long>? = null

    // The clock the probe wait reads; a test sets it.
    internal var now: () -> Long = System::currentTimeMillis

    private fun currentLogin(): String = flareSolverrAuthHeader(
        networkPreferences.flareSolverrUsername.get().trim(),
        networkPreferences.flareSolverrPassword.get(),
    ).orEmpty()

    private fun serverKey(flareSolverrUrl: String): String = flareSolverrUrl + currentLogin()

    /** Whether challenges go to FlareSolverr at all: switched on, with an address to send them to. */
    fun isActive(): Boolean =
        networkPreferences.enableFlareSolverr.get() && networkPreferences.flareSolverrUrl.get().isNotBlank()

    /** Whether [request]'s challenge goes to the server: it is active and can send [request] as asked. */
    fun handles(request: Request): Boolean = isActive() && carries(request)

    // Answered only for a request the server would carry: any other is solved in the WebView under the
    // request's own User-Agent, and a retry sent under the pin would carry a clearance bound to another.
    fun pinnedUserAgentFor(request: Request): String? =
        fsPinByHost[request.url.host]?.takeIf { handles(request) }

    // Only a value OkHttp will send: it refuses any other character with an IllegalArgumentException,
    // which an enqueued call rethrows on its dispatcher thread, so a bad pin would crash every later request.
    internal fun pin(host: String, userAgent: String) {
        if (userAgent.isNotBlank() && userAgent.all { it == '\t' || it in ' '..'~' }) fsPinByHost[host] = userAgent
    }

    fun shouldSkipWebView(host: String): Boolean = fsRequiredHosts.contains(host)

    /**
     * Whether the server can send [request] as asked; one it cannot stays with the WebView. The solvers
     * have only a GET and a POST command, so any other method would go out as a GET and that page be
     * served as its answer. A POST needs a FlareSolverr banner, since Byparr reads only a command's url,
     * and a private channel, since its body (a login form, a token) is as secret as the site's cookies.
     */
    fun carries(request: Request): Boolean {
        val flareSolverrUrl = networkPreferences.flareSolverrUrl.get().trim()
        return when (request.method.uppercase()) {
            "GET", "HEAD" -> true
            "POST" -> isPrivateChannel(flareSolverrUrl) && speaksFlareSolverr(flareSolverrUrl)
            else -> false
        }
    }

    private fun speaksFlareSolverr(flareSolverrUrl: String): Boolean = flareSolverrBannerKept(flareSolverrUrl) == true

    // Null when the server gave no answer, which is never kept.
    private fun flareSolverrBannerKept(flareSolverrUrl: String, boundedEnvelope: Boolean = false): Boolean? {
        val under = serverKey(flareSolverrUrl)
        bannerUnder?.takeIf { it.first == under }?.let { return it.second }
        if (bannerUnansweredAt?.let { it.first == under && now() - it.second < BANNER_RETRY_MS } == true) return null
        val banner = flareSolverrBanner(flareSolverrUrl, boundedEnvelope)
        if (banner == null) bannerUnansweredAt = under to now() else bannerUnder = under to banner
        return banner
    }

    /**
     * Mark a host as WebView-unsolvable so later requests skip the WebView pre-attempt and go
     * straight to FlareSolverr. Called when the WebView solve fails: without this the 30s WebView
     * timeout is re-paid on every request to a host the WebView can't clear (browsing, details,
     * chapter and image loads), each one holding the host's write lock for 30s on an OkHttp thread
     * and queueing every other request to that host behind it. [fsRequiredHosts] is otherwise only populated on an FS success, which never
     * happens for a host FS also can't clear.
     */
    fun markWebViewUnsolvable(host: String) {
        fsRequiredHosts.add(host)
    }

    /**
     * Solve the challenge for [request] through the configured FlareSolverr server and
     * return its fully-fetched response. A fresh solve runs under [CloudflareInterceptor]'s per-host
     * lock, but a host already known to need FlareSolverr is answered here with no lock held, so
     * per-host state in here is shared between concurrent calls. [cookieJar] is the jar of the client sending [request],
     * whose cookies are the ones forwarded.
     */
    fun resolve(request: Request, cookieJar: CookieJar): Response {
        cookieManager.remove(request.url, listOf(CF_CLEARANCE), 0)
        return resolveWithFlareSolverr(networkPreferences.flareSolverrUrl.get().trim(), request, cookieJar).also {
            logBypassServed(it, "solved by FlareSolverr", networkPreferences.verboseLogging.get())
        }
    }

    /**
     * Connectivity check for the settings "Test" button: a sessionless solve of google.com.
     * Reports the failure as a case rather than a sentence, so the settings screen can name it in
     * the reader's own language and still show the technical text. Runs off the main thread.
     */
    suspend fun test(flareSolverrUrl: String): FlareSolverrTestResult = withIOContext {
        val command = flareSolverrCommand("https://www.google.com/", false, null, null, emptyList())
        val body = json.encodeToString(JsonObject.serializer(), command)
            .toRequestBody(jsonMime)
        // A restored address skipped the settings field's check, so it may not parse at all.
        val address = flareSolverrEndpoint(flareSolverrUrl).toHttpUrlOrNull()
            ?: return@withIOContext FlareSolverrTestResult.Failure(
                FlareSolverrTestFailure.UNREACHABLE,
                "not an address",
            )
        val req = Request.Builder()
            .url(address)
            .post(body)
            .build()
        // Whether the call got as far as a connection, so a timeout can be told from an unreachable address.
        var connected = false
        val listener = object : EventListener() {
            override fun connectionAcquired(call: Call, connection: Connection) {
                connected = true
            }
        }
        val text = try {
            flareSolverrClient.newBuilder().eventListener(listener).build().newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    // The solver's own failure says why; a proxy's error page in front of it does not. A 404
                    // is the address's path, which a FastAPI solver answers with a reason of its own.
                    flareSolverrFailureReason(resp.body.string())?.takeIf { resp.code != 404 }?.let { reason ->
                        return@withIOContext FlareSolverrTestResult.Failure(
                            FlareSolverrTestFailure.SOLVE_FAILED,
                            reason,
                        )
                    }
                    return@withIOContext FlareSolverrTestResult.Failure(
                        FlareSolverrTestFailure.ofStatus(resp.code),
                        listOfNotNull("HTTP ${resp.code} ${resp.message}".trim(), resp.header("Location"))
                            .joinToString(" -> "),
                    )
                }
                resp.body.string()
            }
        } catch (e: IOException) {
            return@withIOContext FlareSolverrTestResult.Failure(
                FlareSolverrTestFailure.ofException(e, connected),
                e.message ?: e.toString(),
            )
        }
        val result = try {
            json.decodeFromString(FlareSolverrResponse.serializer(), text)
        } catch (e: SerializationException) {
            // Something served that address, but not the FlareSolverr API: a proxy error page, a
            // sign-in page, or an unrelated service.
            return@withIOContext FlareSolverrTestResult.Failure(
                FlareSolverrTestFailure.NOT_A_SOLVER,
                e.message ?: e.toString(),
            )
        }
        val solution = result.solutionOr { reason ->
            return@withIOContext FlareSolverrTestResult.Failure(FlareSolverrTestFailure.SOLVE_FAILED, reason)
        }
        // Google answers 200 to a browser that got through; a real solve serves the site's status as it is.
        if (solution.status !in 200..299) {
            return@withIOContext FlareSolverrTestResult.Failure(
                FlareSolverrTestFailure.SOLVE_FAILED,
                "solution status: ${solution.status}",
            )
        }
        FlareSolverrTestResult.Success
    }

    private fun resolveWithFlareSolverr(flareSolverrUrl: String, request: Request, cookieJar: CookieJar): Response =
        runFlareSolverrRequest(
            flareSolverrUrl,
            request,
            cookieJar,
            ensureFlareSolverrSession(flareSolverrUrl, request.isRepositoryIndex),
        )

    /**
     * Returns the shared FlareSolverr session id, or null when the server is sessionless (Byparr) or
     * sessions.create otherwise fails. A null result means "send requests without a session"; the
     * solve still proceeds, just without the warm-cookie reuse a FlareSolverr session would give.
     * Only a banner that says "not FlareSolverr" is kept; a create that failed asks again next solve, a probe after BANNER_RETRY_MS.
     */
    private fun ensureFlareSolverrSession(flareSolverrUrl: String, boundedEnvelope: Boolean): String? {
        if (!fsSessionsSupported && sessionlessUnder != serverKey(flareSolverrUrl)) fsSessionsSupported = true
        if (!fsSessionsSupported) return null
        fsSessionId?.let { return it }
        return synchronized(fsSessionLock) {
            if (!fsSessionsSupported) return@synchronized null
            fsSessionId?.let { return@synchronized it }
            // Only real FlareSolverr implements sessions. Byparr is sessionless and 500s on
            // sessions.create (it has no url to navigate), spamming its console with a stack trace.
            // Probe the root banner so we attempt sessions.create only on FlareSolverr.
            when (flareSolverrBannerKept(flareSolverrUrl, boundedEnvelope)) {
                null -> return@synchronized null
                false -> {
                    sessionlessUnder = serverKey(flareSolverrUrl)
                    fsSessionsSupported = false
                    return@synchronized null
                }
                true -> Unit
            }
            val newId = "reikai-${UUID.randomUUID()}"
            val body = """{"cmd":"sessions.create","session":"$newId"}"""
                .toRequestBody(jsonMime)
            val req = Request.Builder()
                .url(flareSolverrEndpoint(flareSolverrUrl))
                .post(body)
                .build()
            val created = runCatching {
                flareSolverrClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@runCatching false
                    val parsed = json.decodeFromString(
                        FlareSolverrResponse.serializer(),
                        resp.readSolverBody(boundedEnvelope),
                    )
                    parsed.status == "ok"
                }
            }.getOrDefault(false)
            // The banner said FlareSolverr, so a failed create is transient: this solve goes sessionless.
            if (!created) return@synchronized null
            fsSessionId = newId
            newId
        }
    }

    /**
     * True only for real FlareSolverr, whose root endpoint returns a JSON banner containing
     * "FlareSolverr". Byparr (and other sessionless solvers) return something else, so we skip the
     * sessions.create command they can't handle. Null when the server gave no answer: unreachable, or a
     * server error such as a proxy's 502 while the solver boots.
     */
    private fun flareSolverrBanner(flareSolverrUrl: String, boundedEnvelope: Boolean): Boolean? = runCatching {
        val req = Request.Builder().url("${flareSolverrUrl.trimEnd('/')}/").get().build()
        flareSolverrClient.newCall(req).execute().use { resp ->
            if (resp.code >= 500) return@use null
            resp.isSuccessful && resp.readSolverBody(boundedEnvelope).contains("FlareSolverr", ignoreCase = true)
        }
    }.getOrNull()

    private fun runFlareSolverrRequest(
        flareSolverrUrl: String,
        request: Request,
        cookieJar: CookieJar,
        sessionId: String?,
    ): Response {
        val targetUrl = request.url.toString()

        // Full-response mode: serve the page FS fetched rather than replay cf_clearance through
        // OkHttp, which Cloudflare's TLS / __cf_bm fingerprinting often rejects.
        // A gated POST is replayed as a POST (FS would otherwise GET the wrong page); FS sends only
        // form-urlencoded postData, so [flareSolverrPostData] re-encodes the body. The JSON DSL
        // keeps the body from breaking the envelope.
        val isPost = request.method.equals("POST", ignoreCase = true)
        val postData = request.body?.takeIf { isPost }?.let(::flareSolverrPostData)
        val forwarded = cookiesForSolver(flareSolverrUrl, cookieJar, request)
        val command = flareSolverrCommand(targetUrl, isPost, postData, sessionId, forwarded)
        val body = json.encodeToString(JsonObject.serializer(), command)
            .toRequestBody(jsonMime)

        val fsRequest = Request.Builder()
            .url(flareSolverrEndpoint(flareSolverrUrl))
            .post(body)
            .build()

        val result = flareSolverrClient.newCall(fsRequest).execute().use { fsResponse ->
            val boundedEnvelope = request.isRepositoryIndex
            // A solver answers every failure with an error status and says why in the body.
            if (!fsResponse.isSuccessful) {
                val reason = flareSolverrFailureReason(fsResponse.readSolverBody(boundedEnvelope))
                throw IOException(
                    listOfNotNull("FlareSolverr returned HTTP ${fsResponse.code}", reason).joinToString(": "),
                )
            }
            if (boundedEnvelope) {
                json.decodeFromBufferedSource(
                    FlareSolverrResponse.serializer(),
                    fsResponse.body.source().capRepositorySolverEnvelope(),
                )
            } else {
                json.decodeFromString(FlareSolverrResponse.serializer(), fsResponse.body.string())
            }
        }
        val solution = result.solutionOr { throw IOException("FlareSolverr error: $it") }

        // The site's own refusal is its answer, served as OkHttp would hand it over, so a source can
        // act on it (MadaraChapterEndpoint repairs a refused chapter request). A page still challenged
        // is the server's failure.
        val passed = solution.status in 200..299
        if (!passed && isCloudflareChallenge(solution.headers.toList())) {
            throw IOException("FlareSolverr solution status: ${solution.status}")
        }

        // The solver's cookies belong to the page its browser landed on, which a redirect may have moved
        // to another site, and CookieManager drops a cookie whose Domain does not match the url it is set under.
        val landedUrl = solution.url.toHttpUrlOrNull() ?: request.url
        val hosts = setOf(request.url.host, landedUrl.host)
        if (passed) {
            // Best-effort: stash cookies + UA so unrelated future requests to this host can succeed
            // without re-invoking FS. The current request's correctness comes from the synthetic
            // response we build below, not from these.
            cookiesToKeep(solution.cookies, forwarded).forEach { fsCookie ->
                cookieManager.saveCookieString(landedUrl, fsCookie.toRawCookieString(landedUrl.host))
            }
            hosts.forEach { pin(it, solution.userAgent) }
        }

        // Mark the hosts as known-FS so the next request skips the WebView pre-attempt.
        fsRequiredHosts.addAll(hosts)

        return buildResponseFromFlareSolverr(request, solution)
    }

    private fun Response.readSolverBody(boundedEnvelope: Boolean): String {
        if (!boundedEnvelope) return body.string()
        return body.source().capRepositorySolverEnvelope().asResponseBody(body.contentType()).string()
    }

    /** The solution, or why the reply is not one: the rule the solve and the Test row both apply. */
    private inline fun FlareSolverrResponse.solutionOr(rejected: (String) -> Nothing): FlareSolverrSolution {
        if (status != "ok") rejected(message.ifBlank { "status: $status" })
        return solution ?: rejected("no solution in the response")
    }

    private fun buildResponseFromFlareSolverr(request: Request, solution: FlareSolverrSolution): Response {
        val reportedContentType = solution.headers
            .entries.firstOrNull { it.key.equals("content-type", ignoreCase = true) }
            ?.value
            ?: "text/html; charset=UTF-8"

        // A browser-based solver (Byparr/Camoufox, FlareSolverr/Chrome) renders a JSON-API response
        // inside its built-in JSON/plaintext viewer (<html>...<pre>{json}</pre>...), so a JSON source
        // (or light-novel plugin) would receive HTML and fail to parse. Unwrap it back to the raw JSON
        // the caller expects; HTML page sources are untouched (their <pre>, if any, isn't JSON).
        val unwrappedJson = unwrapBrowserJsonViewer(solution.response)
        val responseText = unwrappedJson ?: solution.response
        if (request.isRepositoryIndex && responseText.utf8Size() > MAX_REPOSITORY_INDEX_BYTES) {
            throw RepositoryIndexTooLargeException()
        }
        val contentType = if (unwrappedJson != null) jsonMime.toString() else reportedContentType

        val body = responseText.toResponseBody(contentType.toMediaTypeOrNull())

        // Content-Type follows [contentType], so it stays consistent with any JSON unwrap.
        val headers = decodedBodyHeaders(solution.headers.toList()).newBuilder()
            .set("Content-Type", contentType)
            .build()

        // Where the server's browser landed, as OkHttp reports a followed redirect: a caller reads it
        // for the page a redirect named (MadaraChapterEndpoint's permalink, an LN plugin's final url).
        val landed = solution.url.toHttpUrlOrNull()?.let { request.newBuilder().url(it).build() } ?: request

        return Response.Builder()
            .request(landed)
            .protocol(Protocol.HTTP_1_1)
            .code(solution.status)
            .message(if (solution.status in 200..299) "OK" else "FlareSolverr")
            .headers(headers)
            .body(body)
            .build()
    }
}

/** What the settings "Test" button learned about the configured server. */
sealed interface FlareSolverrTestResult {
    data object Success : FlareSolverrTestResult

    /** [detail] is the untranslated technical text: the status line, or the exception's message. */
    data class Failure(val reason: FlareSolverrTestFailure, val detail: String) : FlareSolverrTestResult
}

enum class FlareSolverrTestFailure {
    AUTH_REQUIRED,
    FORBIDDEN,
    NOT_FOUND,
    SOLVER_DOWN,
    HTTP_ERROR,
    TIMED_OUT,
    UNREACHABLE,
    NOT_A_SOLVER,
    SOLVE_FAILED,
    LOGIN_NOT_PRIVATE,
    REDIRECTED,
    ;

    companion object {
        /** A proxy in front of the server answers before it does, so these statuses are about the
         *  proxy rather than the solve: 407 is a proxy's own challenge, 401 a password on the path,
         *  and a gateway status means the proxy is up while the solver behind it is not, which a
         *  cold solver produces for its whole startup. */
        fun ofStatus(code: Int): FlareSolverrTestFailure = when (code) {
            401, 407 -> AUTH_REQUIRED
            403 -> FORBIDDEN
            404 -> NOT_FOUND
            502, 503, 504 -> SOLVER_DOWN
            in 300..399 -> REDIRECTED
            else -> HTTP_ERROR
        }

        // A timeout once [connected] is not an unreachable address: something answered and then took
        // too long. One while connecting is: nothing answered at all, as for a LAN address off the LAN.
        fun ofException(e: IOException, connected: Boolean): FlareSolverrTestFailure = when {
            e is FlareSolverrLoginRefusedException -> LOGIN_NOT_PRIVATE
            e is InterruptedIOException && connected -> TIMED_OUT
            else -> UNREACHABLE
        }
    }
}

/**
 * Why the solver says a command failed: FlareSolverr and Solverr send `status: "error"` with a
 * `message`, Byparr a FastAPI `detail`, a sentence or a list of `msg`. Null for any other body, such
 * as a proxy's error page, so its status still decides how the failure reads.
 */
internal fun flareSolverrFailureReason(body: String): String? {
    val reply = runCatching { Json.parseToJsonElement(body) as? JsonObject }.getOrNull() ?: return null
    val message = (reply["message"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
    if ((reply["status"] as? JsonPrimitive)?.contentOrNull == "error" && message != null) return message
    return when (val detail = reply["detail"]) {
        is JsonPrimitive -> detail.contentOrNull?.takeIf { it.isNotBlank() }
        is JsonArray -> detail.mapNotNull { ((it as? JsonObject)?.get("msg") as? JsonPrimitive)?.contentOrNull }
            .joinToString("; ")
            .ifBlank { null }
        else -> null
    }
}

/** Where every command to the solver at [flareSolverrUrl] is posted, a trailing slash on the address or not. */
internal fun flareSolverrEndpoint(flareSolverrUrl: String): String = "${flareSolverrUrl.trimEnd('/')}/v1"

/** The site's cookies a solve hands the solver at [flareSolverrUrl], none over a channel [isPrivateChannel] refuses. */
internal fun cookiesForSolver(flareSolverrUrl: String, cookieJar: CookieJar, request: Request): List<Cookie> =
    if (isPrivateChannel(flareSolverrUrl)) cookiesSent(cookieJar, request) else emptyList()

/**
 * Whether a secret may travel to the FlareSolverr at [flareSolverrUrl]: over https, or in the clear
 * only to the user's own network or mesh VPN. The site's cookies and the proxy login both go through this.
 */
fun isPrivateChannel(flareSolverrUrl: String): Boolean {
    val url = flareSolverrUrl.trim().toHttpUrlOrNull() ?: return false
    if (url.isHttps) return true
    val host = url.host.lowercase()
    if (host == "localhost" || ('.' !in host && ':' !in host)) return true
    if (LOCAL_SUFFIXES.any { host.endsWith(it) }) return true
    if (host.endsWith(".ts.net")) return url.port !in TAILSCALE_PUBLIC_PORTS
    if (MESH_SUFFIXES.any { host.endsWith(it) }) return true
    if (':' in host) return host == "::1" || host.startsWith("fc") || host.startsWith("fd") || host.startsWith("fe80")
    val octets = host.split('.').map { it.toIntOrNull() ?: return false }
    if (octets.size != 4) return false
    val (a, b) = octets
    return a == 10 || a == 127 || (a == 172 && b in 16..31) || (a == 192 && b == 168) ||
        (a == 169 && b == 254) || (a == 100 && b in 64..127)
}

private val LOCAL_SUFFIXES = listOf(".local", ".lan", ".home.arpa", ".internal")

// NetBird's peer names, hosted and its self-hosted default, which resolve only inside the mesh.
private val MESH_SUFFIXES = listOf(".netbird.cloud", ".netbird.selfhosted")

// A Tailscale name resolves only inside the tailnet unless Funnel publishes it, to relays taking https
// on 443, 8443 and 10000; 80 too, since how a relay answers plain http there is undocumented.
private val TAILSCALE_PUBLIC_PORTS = setOf(80, 443, 8443, 10000)

/**
 * The solver's cookies worth storing: not one it only echoed back from [forwarded], which returns
 * without the flags the app's copy has and would be saved beside it, wider and without Secure.
 */
internal fun cookiesToKeep(solved: List<FlareSolverrCookie>, forwarded: List<Cookie>): List<FlareSolverrCookie> =
    solved.filterNot { fs -> forwarded.any { it.name == fs.name && it.value == fs.value } }

/**
 * A POST body as the url-encoded form FlareSolverr posts. A form body, or a multipart one of plain
 * text fields (an LN plugin's FormData), is re-encoded field by field: sent raw, a multipart body
 * reaches the site as one mangled field. Spaces go as `%20`, since the solver keeps a `+` literal.
 * Anything else, a file part included, is sent as its raw text, which is all the solver can carry.
 */
internal fun flareSolverrPostData(body: RequestBody): String {
    val fields = when (body) {
        is FormBody -> (0 until body.size).map { body.name(it) to body.value(it) }
        is MultipartBody -> body.parts.map { part ->
            val disposition = part.headers?.get("Content-Disposition").orEmpty()
            val name = FORM_FIELD_NAME.find(disposition)?.groupValues?.get(1)
            if (name == null || "filename=" in disposition) return rawText(body)
            name.replace("%22", "\"") to rawText(part.body)
        }
        else -> return rawText(body)
    }
    return fields.joinToString("&") { (name, value) -> "${formEncode(name)}=${formEncode(value)}" }
}

private val FORM_FIELD_NAME = Regex("""name="([^"]*)"""")

private fun rawText(body: RequestBody): String = Buffer().also { body.writeTo(it) }.readUtf8()

private fun formEncode(text: String): String = URLEncoder.encode(text, "UTF-8").replace("+", "%20")

/**
 * The command for one FlareSolverr request. The site's cookies from the app's jar go along, since
 * the solver's browser holds none of them and a page behind a login would otherwise come back signed
 * out. Cloudflare's own stay behind: the solver earns its own, and an app-side one is bound to a
 * fingerprint its browser does not have. Internal so which cookies travel is unit-testable.
 */
internal fun flareSolverrCommand(
    targetUrl: String,
    isPost: Boolean,
    postData: String?,
    sessionId: String?,
    cookies: List<Cookie>,
): JsonObject = buildJsonObject {
    put("cmd", if (isPost) "request.post" else "request.get")
    put("url", targetUrl)
    if (isPost) put("postData", postData ?: "")
    if (sessionId != null) put("session", sessionId)
    put("maxTimeout", 60000)
    val forwarded = cookies.filterNot { it.name.startsWith("cf_") || it.name.startsWith("__cf") }
    if (forwarded.isNotEmpty()) {
        putJsonArray("cookies") {
            forwarded.forEach { cookie ->
                addJsonObject {
                    put("name", cookie.name)
                    put("value", cookie.value)
                }
            }
        }
    }
}

/**
 * A browser-based solver wraps a JSON-API response in the browser's JSON viewer (a `<pre>` holding
 * the JSON, in Firefox and Chrome alike), which a JSON source then fails to parse. Returns the raw
 * JSON when [response] is such a wrapper, else null (serve as-is): markup whose first `<pre>`,
 * entity-decoded via [org.jsoup.nodes.Element.wholeText], is itself JSON and holds all the page's
 * text, as a viewer's does; a page with text of its own beside it is a page. Internal for tests.
 */
internal fun unwrapBrowserJsonViewer(response: String): String? {
    if (!response.trimStart().startsWith('<')) return null
    if (!response.contains("<pre", ignoreCase = true)) return null
    val document = Jsoup.parse(response)
    val element = document.selectFirst("pre") ?: return null
    if (document.body().text() != element.text()) return null
    val pre = element.wholeText().trim()
    if (!pre.startsWith('{') && !pre.startsWith('[')) return null
    // A page's own <pre> can open with a bracket too ("[Chapter 12]"); the viewers only ever wrap JSON.
    return pre.takeIf { runCatching { Json.parseToJsonElement(it) }.isSuccess }
}

@Serializable
private data class FlareSolverrResponse(
    val status: String,
    val message: String = "",
    // Nullable because sessions.create responses have no solution field.
    val solution: FlareSolverrSolution? = null,
)

@Serializable
private data class FlareSolverrSolution(
    val url: String = "",
    val status: Int = 0,
    val headers: Map<String, String> = emptyMap(),
    val response: String = "",
    val cookies: List<FlareSolverrCookie> = emptyList(),
    @SerialName("userAgent") val userAgent: String = "",
)

@Serializable
// internal so toRawCookieString's leading-dot domain logic is unit-testable.
internal data class FlareSolverrCookie(
    val name: String,
    val value: String,
    val domain: String = "",
    val path: String = "/",
    // FlareSolverr passes Selenium's cookies on, which name it `expiry`; Byparr's Playwright says `expires`.
    @JsonNames("expiry") val expires: Double = -1.0,
    val httpOnly: Boolean = false,
    val secure: Boolean = false,
) {
    fun toRawCookieString(requestHost: String): String = buildString {
        append("$name=$value")
        // Preserve (or add) a leading dot so Android CookieManager treats this as a domain
        // cookie that matches the apex domain and all its subdomains.
        val dom = when {
            domain.isBlank() -> ".$requestHost"
            domain.startsWith('.') -> domain
            else -> ".$domain"
        }
        append("; Domain=$dom")
        append("; Path=$path")
        if (expires > 0) {
            val fmt = SimpleDateFormat("EEE, dd-MMM-yyyy HH:mm:ss z", Locale.US)
            fmt.timeZone = TimeZone.getTimeZone("GMT")
            append("; Expires=${fmt.format(Date((expires * 1000).toLong()))}")
        }
        if (secure) append("; Secure")
        if (httpOnly) append("; HttpOnly")
    }
}
