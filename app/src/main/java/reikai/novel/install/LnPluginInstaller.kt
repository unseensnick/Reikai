package reikai.novel.install

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.network.awaitSuccess
import eu.kanade.tachiyomi.util.lang.Hash
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import logcat.LogPriority
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.ResponseBody.Companion.asResponseBody
import reikai.domain.novel.LnInstalledPluginMetadata
import reikai.domain.novel.LnSourceIdentity
import reikai.domain.novel.NovelPreferences
import reikai.network.capRepositoryIndex
import reikai.network.repositoryIndexRequest
import reikai.novel.host.LnPluginHost
import reikai.novel.host.LnPluginInfo
import reikai.novel.host.LnPluginLoader
import reikai.novel.host.loggableUrl
import reikai.novel.registry.LnRegistry
import reikai.novel.registry.LnRegistryEntry
import reikai.novel.registry.LnRegistryFetcher
import reikai.novel.registry.LnRepoInfo
import reikai.novel.registry.LnRepoResult
import reikai.novel.registry.byPluginUrl
import reikai.novel.registry.fetchEach
import reikai.novel.registry.listedPlugins
import reikai.novel.registry.pluginRepos
import reikai.novel.source.LnPluginSource
import reikai.novel.source.NovelChapterStylesheet
import reikai.novel.source.NovelSourceManager
import reikai.util.runCatchingCancellable
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.core.common.util.system.logcat
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Installs and uninstalls light-novel plugins, and owns the app-scoped [LnPluginHost].
 * [installFromUrl] downloads, loads, registers and persists a plugin URL; [loadInstalled] and
 * [ensureLoaded] re-load every installed plugin into the host on app start, populating the shared
 * [NovelSourceManager] from persistence once per process; [fetchRepo] parses a registry's
 * `plugins.min.json` index.
 */
@Inject
@SingleIn(AppScope::class)
@ContributesBinding(AppScope::class)
class LnPluginInstaller(
    private val networkHelper: NetworkHelper,
    private val loader: LnPluginLoader,
    private val manager: NovelSourceManager,
    private val prefs: NovelPreferences,
    private val host: LnPluginHost,
) : LnRegistryFetcher {

    // Serializes the bulk load so two ensureLoaded calls don't double-load. Deliberately NOT held by
    // install/uninstall, so a tap-to-install never blocks behind an in-progress (possibly slow, e.g. a
    // down repo) ensureLoaded; those meet a pass only on the one plugin's lock in [urlLocks].
    // ExtensionManager.loadMutex holds the app scans the same way, so a reload cannot be overwritten by
    // an in-flight load on either side (docs/dev/subsystems/browse-and-sources.md).
    private val loadMutex = Mutex()

    // One lock per canonical plugin URL, held by a pass's load of it and by an install or uninstall of
    // it, so neither publishes over the other while different plugins never wait. Always taken before
    // [registryMutex], and by uninstall in sorted order.
    private val urlLocks = ConcurrentHashMap<String, Mutex>()

    // Guards every read-modify-write of the two persisted registries (installed urls, installed
    // metadata); the seen sources are the manager's, which both kinds write. Update-all fans installs
    // out in parallel, so without this two of them read the same map, and the slower write drops the
    // other plugin's record. Never held across network work: a repo fetch happens outside it and the
    // map is re-read inside.
    private val registryMutex = Mutex()

    // Canonical URLs already loaded + registered this process. ensureLoaded retries only the installed
    // URLs NOT in here, so a plugin whose load failed once (a missing script's download hitting a
    // network blip or Cloudflare) heals on a later novel-screen open instead of needing a cold restart.
    private val loadedUrls: MutableSet<String> = ConcurrentHashMap.newKeySet()

    // When each failed URL last failed. Every novel screen waits on the pass, so a plugin that keeps failing
    // is retried at most once per RETRY_FAILED_AFTER_MS rather than on every open; loadInstalled and retryLoad ignore it.
    private val failedAt = ConcurrentHashMap<String, Long>()

    // The clock the retry wait reads; a test sets it.
    internal var now: () -> Long = System::currentTimeMillis

    /**
     * Installed plugins whose last load failed, by canonical URL. Kept until a load or install of that
     * URL succeeds or it is uninstalled, so the Extensions list can offer the reason and an uninstall.
     */
    val failures: StateFlow<Map<String, LnPluginLoadFailure>>
        field = MutableStateFlow<Map<String, LnPluginLoadFailure>>(emptyMap())

    /** Whether a load pass has run this process, whatever it loaded; see [awaitFirstLoad]. */
    val firstLoadDone: StateFlow<Boolean>
        field = MutableStateFlow(false)

    // Below every field reload reads. A plugin can declare its site, filters and image headers from its settings,
    // which its source copies at load, so a write to its storage loads it again.
    init {
        host.onStorageChanged = ::reload
    }

    /** Load any installed plugins not yet registered this process, in parallel. Retries previously
     *  failed ones once their wait is up, so a novel screen opened later self-heals a transient failure. */
    suspend fun ensureLoaded() {
        loadMutex.withLock { loadPendingLocked() }
    }

    /**
     * Runs the first load pass if none has run yet, then returns without retrying anything, as Mihon's
     * source manager awaits its first extension scan. A lookup calls this, so a broken plugin is not
     * loaded again per novel or per chapter; [ensureLoaded] at a screen or run start does the retrying.
     */
    suspend fun awaitFirstLoad() {
        if (firstLoadDone.value) return
        loadMutex.withLock { if (!firstLoadDone.value) loadPendingLocked() }
    }

    /**
     * A Retry the user pressed on [pluginId]'s failed load: reads that plugin's URLs now, past the wait an
     * automatic pass keeps, and leaves every other plugin to [ensureLoaded].
     */
    suspend fun retryLoad(pluginId: String) {
        loadMutex.withLock { loadUrlsLocked(urlsOf(pluginId) - loadedUrls) }
    }

    /** Loads [pluginId] again where it is loaded, so its source carries what its storage now says. */
    internal suspend fun reload(pluginId: String) {
        loadMutex.withLock { loadUrlsLocked(urlsOf(pluginId).filterTo(HashSet()) { it in loadedUrls }) }
    }

    // Not marked done when cancelled, so a screen closed mid-load leaves the next lookup to load.
    private suspend fun loadPendingLocked() {
        val at = now()
        val due = (prefs.installedPluginUrls().get() - loadedUrls)
            .filterTo(mutableSetOf()) { url -> failedAt[url]?.let { at - it >= RETRY_FAILED_AFTER_MS } ?: true }
        loadUrlsLocked(due)
        firstLoadDone.value = true
    }

    suspend fun installFromUrl(
        pluginJsUrl: String,
        metadata: LnInstalledPluginMetadata? = null,
    ): LnPluginSource {
        val canonical = canonicalizePluginUrl(pluginJsUrl)
        return withUrlLocks(listOf(canonical)) { installLocked(canonical, metadata) }
    }

    private suspend fun installLocked(canonical: String, metadata: LnInstalledPluginMetadata?): LnPluginSource {
        val src = loader.download(canonical)
        // A new script reads its plugin's storage while it is read only when it is an update of the plugin
        // already installed from this URL; a script declaring anyone else's id reads none.
        val installedAs = prefs.installedPluginMetadata().get()[canonical]?.pluginId
        val info = host.inspectPlugin(src, metadata?.iconUrl, metadata?.lang, trustedId = installedAs)
        // Before storing, so a plugin claiming a built-in's id is refused without leaving a script behind.
        manager.requireRegistrable(info.id)
        val storeStylesheet = fetchStylesheet(canonical, metadata?.customCssUrl)
        // Stored only once it loads, so a broken new version leaves the installed one in place. In one go from here, as
        // a stop part way would leave the new script beside the old stylesheet and record
        return withContext(NonCancellable) { storeInstall(canonical, metadata, src, info, storeStylesheet) }
    }

    private suspend fun storeInstall(
        canonical: String,
        metadata: LnInstalledPluginMetadata?,
        src: String,
        info: LnPluginInfo,
        storeStylesheet: suspend () -> NovelChapterStylesheet?,
    ): LnPluginSource {
        loader.store(canonical, src)
        val source = LnPluginSource(host, info, storeStylesheet())

        // A plugin's identity is [info.id], not its URL. Drop any prior install of the same plugin (the
        // same plugin from a different/old repo, or a URL carried in by a restore) so installing
        // REPLACES it instead of leaving a duplicate URL that reloads on the next launch. Registered in
        // the same lock as the stale URLs leave, which a pass loading one of them checks before it publishes.
        val staleUrls = registryMutex.withLock {
            val currentMetadata = prefs.installedPluginMetadata().get()
            val stale = currentMetadata.filterValues { it.pluginId == info.id }.keys - canonical
            // The sign-in the old script captured is not this script's; dropped before the script can run.
            if (stale.isNotEmpty()) host.forgetWebStorage(info.id)
            host.retainPlugin(info.id, src)
            val record = (metadata ?: LnInstalledPluginMetadata(pluginId = info.id))
                .copy(
                    pluginId = info.id,
                    version = info.version ?: metadata?.version,
                    repoUrl = metadata?.repoUrl ?: currentMetadata[canonical]?.repoUrl,
                )
            prefs.installedPluginUrls().set(prefs.installedPluginUrls().get() - stale + canonical)
            prefs.installedPluginMetadata().set(currentMetadata - stale + (canonical to record))
            manager.register(source)
            loadedUrls.removeAll(stale)
            loadedUrls.add(canonical)
            failures.update { it - stale - canonical }
            stale
        }
        rememberSeenSources(mapOf(canonical to source))
        staleUrls.forEach { val _ = loader.delete(it) }

        logcat(LogPriority.INFO) { "installed plugin ${info.id} from ${loggableUrl(canonical)}" }
        return source
    }

    /**
     * Force a full re-load of every installed plugin (e.g. a manual "reload sources"), retrying any
     * that previously failed. Individual failures are logged and skipped so one bad URL doesn't block
     * the rest. Prefer [ensureLoaded] for the lazy on-open path.
     */
    suspend fun loadInstalled() {
        loadMutex.withLock {
            loadedUrls.clear()
            loadUrlsLocked(prefs.installedPluginUrls().get())
        }
    }

    /**
     * Load [urls] into the app-scoped host in parallel and register the successes, each from its stored
     * script. The reads overlap, each script in an engine of its own, as many at once as the host allows. Successful URLs are recorded in [loadedUrls]; failures go to [failures] and are left
     * out so a later [ensureLoaded] retries them. Caller must hold [loadMutex]. Lazily backfills missing
     * iconUrl/lang for legacy installs.
     */
    private suspend fun loadUrlsLocked(urls: Set<String>) {
        if (urls.isEmpty()) return
        val metadata = backfillMetadata(urls)
        val loaded = coroutineScope {
            urls.map { url ->
                async { withUrlLocks(listOf(url)) { loadUrl(url, metadata[url]) }?.let { url to it } }
            }.awaitAll()
        }.filterNotNull()
        rememberSeenSources(loaded.toMap())
    }

    /**
     * Loads one installed plugin from its stored script and publishes the outcome for [url]: the source,
     * its version, or its failure. Caller holds [url]'s lock, so an install or uninstall of it that ran
     * while this pass waited is seen here; one that removed [url] as another URL's stale copy is seen at
     * publishing. Null when it failed or is no longer installed.
     */
    private suspend fun loadUrl(url: String, metadata: LnInstalledPluginMetadata?): LnPluginSource? {
        if (url !in prefs.installedPluginUrls().get()) return null
        val loaded = runCatchingCancellable {
            val stored = loader.installed(url)
            val src = stored ?: downloadMissingScript(url, metadata)
            val info = host.inspectPlugin(src, metadata?.iconUrl, metadata?.lang, expectedId = metadata?.pluginId)
            // Recorded as this plugin's load failure rather than thrown from the register below.
            manager.requireRegistrable(info.id)
            // A missing script means the stylesheet went with it, so it is fetched again with it, and both are stored in
            // one go: a script stored alone is found by every later load, which then never fetches the stylesheet.
            val stylesheet = if (stored == null) {
                val storeStylesheet = fetchStylesheet(url, metadata?.customCssUrl)
                withContext(NonCancellable) {
                    loader.store(url, src)
                    storeStylesheet()
                }
            } else {
                loader.installedStylesheet(url)?.let(::NovelChapterStylesheet)
            }
            LnPluginSource(host, info, stylesheet) to src
        }.onFailure { logcat(LogPriority.ERROR, it) { "loadInstalled: failed for ${loggableUrl(url)}" } }
        return registryMutex.withLock {
            if (url !in prefs.installedPluginUrls().get()) return@withLock null
            loaded.map { (source, src) ->
                // Here and not at the read, so a pass for a URL an install replaced meanwhile never
                // puts the old script back in the host.
                host.retainPlugin(source.id, src)
                source
            }.onSuccess { source ->
                manager.register(source)
                loadedUrls += url
                failedAt -= url
                failures.update { it - url }
                recordLoadedVersion(url, source)
            }.onFailure { error ->
                failedAt[url] = now()
                val seen = prefs.seenNovelSources().get()[metadata?.pluginId]
                failures.update { it + (url to LnPluginLoadFailure.of(url, error, metadata, seen)) }
            }.getOrNull()
        }
    }

    /** Takes [urls]' locks in sorted order, so two callers locking overlapping sets cannot deadlock. */
    private suspend fun <T> withUrlLocks(urls: Collection<String>, block: suspend () -> T): T {
        val held = ArrayList<Mutex>()
        try {
            urls.toSortedSet().forEach { url ->
                val lock = urlLocks.getOrPut(url) { Mutex() }
                lock.lock()
                held += lock
            }
            return block()
        } finally {
            held.asReversed().forEach { it.unlock() }
        }
    }

    /**
     * Stores the chapter stylesheet the registry names for the plugin at [pluginUrl], or removes the stored
     * one when it names none, as LNReader does on install. A failed fetch keeps the stored one rather than
     * failing the install over styling.
     */
    private suspend fun fetchStylesheet(pluginUrl: String, cssUrl: String?): suspend () -> NovelChapterStylesheet? {
        val css = cssUrl?.let {
            runCatchingCancellable { loader.download(it) }.getOrElse { e ->
                logcat(LogPriority.WARN, e) { "plugin stylesheet download failed: ${loggableUrl(it)}" }
                return { loader.installedStylesheet(pluginUrl)?.let(::NovelChapterStylesheet) }
            }
        }
        return {
            loader.storeStylesheet(pluginUrl, css)
            css?.let(::NovelChapterStylesheet)
        }
    }

    /**
     * Fetch the script for an installed plugin this device has none stored for, which a cleared data dir
     * loses, so the plugin is not left listed as installed with nothing able to run. A plugin URL serves
     * the repo's newest script, so it is taken only when it is the version recorded as installed: any
     * other would be an update the user never chose, and is reported missing for a reinstall by tap.
     */
    private suspend fun downloadMissingScript(url: String, metadata: LnInstalledPluginMetadata?): String {
        val recorded = metadata?.version
            ?: throw LnPluginScriptMissingException(url, IllegalStateException("no installed version recorded"))
        return runCatchingCancellable {
            val script = loader.download(url)
            // No trusted id: the version check below may yet reject this script, so it reads no storage.
            val served = host.inspectPlugin(script, expectedId = metadata.pluginId, trustedId = null).version
            check(served == recorded) { "the repo now serves version $served, installed $recorded" }
            script
        }.getOrElse { throw LnPluginScriptMissingException(url, it) }
    }

    /**
     * Records the version a plugin reports for itself, which is the one actually running. The repo's
     * version is not: a record written from it, or a URL pasted without one, would hide an update.
     * Caller holds [registryMutex] and has checked [url] is still installed.
     */
    private fun recordLoadedVersion(url: String, source: LnPluginSource) {
        val version = source.version.ifEmpty { return }
        val current = prefs.installedPluginMetadata().get()
        val record = current[url] ?: LnInstalledPluginMetadata(pluginId = source.id)
        if (record.version == version) return
        prefs.installedPluginMetadata().set(current + (url to record.copy(version = version)))
    }

    /**
     * Records which added repo lists each installed URL in [results], so an update check later waits out
     * only that repo's outage (findPluginUpdates). A URL no repo lists keeps the repo it had.
     */
    suspend fun recordRepos(results: Map<String, LnRepoResult>) {
        val listedBy = pluginRepos(results)
        if (listedBy.isEmpty()) return
        registryMutex.withLock {
            val current = prefs.installedPluginMetadata().get()
            val updated = current.mapValues { (url, record) ->
                listedBy[url]?.let { record.copy(repoUrl = it) } ?: record
            }
            if (updated != current) prefs.installedPluginMetadata().set(updated)
        }
    }

    /**
     * Cache the display identity (name / icon / lang) of each source, loaded from its URL, by plugin id, so the Browse
     * migration list can render a source even after its plugin is uninstalled. Merged in (an install
     * refreshes a renamed source) and never pruned by [uninstall], which is what makes the stub row
     * survive removal.
     */
    private suspend fun rememberSeenSources(sources: Map<String, LnPluginSource>) {
        manager.rememberSeen(
            sources.entries.associate { (url, source) ->
                source.id to LnSourceIdentity(
                    name = source.name,
                    iconUrl = source.iconUrl,
                    lang = source.lang,
                    site = source.site,
                    imageHeaders = source.imageHeaders,
                    origin = originOf(url),
                )
            },
        )
    }

    private fun originOf(url: String) = Hash.sha256(url)

    /**
     * Returns a metadata map covering [urls], populating any URL whose stored metadata lacks an
     * iconUrl or lang by scanning every added repo's registry once and writing resolved records
     * back. Returns the current map unchanged when nothing needs backfilling.
     */
    private suspend fun backfillMetadata(urls: Set<String>): Map<String, LnInstalledPluginMetadata> {
        val current = prefs.installedPluginMetadata().get()
        val needs = urls.filter {
            val record = current[it]
            record?.iconUrl == null || record.lang == null
        }
        if (needs.isEmpty()) return current
        val repos = prefs.addedRepoUrls().get()
        if (repos.isEmpty()) return current
        val entries = fetchEach(repos).listedPlugins()
        if (entries.isEmpty()) return current
        val updated = current.toMutableMap()
        needs.forEach { pluginUrl ->
            val match = entries.byPluginUrl(pluginUrl)
                ?: return@forEach
            // The version stays whatever was recorded: the repo's is not necessarily the one installed.
            updated[pluginUrl] = (current[pluginUrl] ?: LnInstalledPluginMetadata(pluginId = match.id))
                .copy(iconUrl = match.iconUrl, lang = match.lang)
        }
        if (updated == current) return current
        // Re-read under the lock rather than writing the snapshot taken before the repo fetch above:
        // an install can land during it, and only the backfilled keys belong to this pass. A URL an
        // uninstall or a replacing install removed meanwhile is not written back.
        return registryMutex.withLock {
            val latest = prefs.installedPluginMetadata().get()
            val installed = prefs.installedPluginUrls().get()
            val merged = latest + needs.filter { it in installed }.mapNotNull { url -> updated[url]?.let { url to it } }
            if (merged != latest) prefs.installedPluginMetadata().set(merged)
            merged
        }
    }

    /**
     * Remove a plugin from persistence and unregister its source. Removes EVERY URL mapped to this
     * plugin id (a plugin can have several if it was installed from more than one repo or carried in by
     * a restore), so uninstall fully removes it instead of leaving a sibling URL that reloads on the
     * next launch. The loaded plugin instance stays in the host until the host is destroyed; that's
     * fine because the source is no longer reachable through the manager. Its settings and logins stay
     * for a reinstall, as a Mihon extension's source preferences outlive its uninstall.
     */
    suspend fun uninstall(pluginId: String, pluginJsUrl: String? = null) {
        // Resolve the URL(s) to drop from the plugin id against FRESH metadata, not a caller-cached
        // snapshot: a UI map built off manager.sources can lag a same-session install and would strand
        // the plugin. Resolved again under the locks, for an install that landed while this waited.
        val explicit = pluginJsUrl?.let { setOf(canonicalizePluginUrl(it)) }.orEmpty()
        val locked = registryMutex.withLock { urlsOf(pluginId) } + explicit
        val urlsToRemove = withUrlLocks(locked) {
            val remove = registryMutex.withLock {
                val remove = urlsOf(pluginId) + explicit
                prefs.installedPluginUrls().set(prefs.installedPluginUrls().get() - remove)
                prefs.installedPluginMetadata().set(prefs.installedPluginMetadata().get() - remove)
                loadedUrls.removeAll(remove)
                failures.update { it - remove }
                manager.unregister(pluginId)
                remove
            }
            remove.forEach { val _ = loader.delete(it) }
            remove
        }
        logcat(LogPriority.INFO) { "uninstalled plugin $pluginId (${urlsToRemove.size} url(s))" }
    }

    /**
     * Whether [pluginId] is installed, loaded or not. One that failed with no record of its id is this one where it is
     * at the address [pluginId] was last loaded from ([origin]); with no such record it may be any, so it counts as this
     * one: the caller would otherwise pay for a chapter's copy at another source.
     */
    fun hasInstalled(pluginId: String, origin: String?): Boolean {
        val metadata = prefs.installedPluginMetadata().get()
        return prefs.installedPluginUrls().get().any { metadata[it]?.pluginId == pluginId } ||
            failures.value.any { (url, failure) ->
                failure.pluginId == null && (origin == null || origin == originOf(url))
            }
    }

    private fun urlsOf(pluginId: String): Set<String> =
        prefs.installedPluginMetadata().get().filterValues { it.pluginId == pluginId }.keys

    /**
     * Fetch + parse an lnreader plugin registry's JSON index. Caller decides what to do with the
     * entries (typically: present a list and call [installFromUrl] for each chosen entry's `url`).
     */
    override suspend fun fetchRepo(repoJsonUrl: String): List<LnRegistryEntry> = withIOContext {
        LnRegistry.parse(repositoryText(repoJsonUrl))
    }

    override suspend fun fetchInfo(repoJsonUrl: String): LnRepoInfo? = withIOContext {
        repoJsonUrl.toHttpUrlOrNull()?.resolve("repo.json")
            ?.let { LnRegistry.parseInfo(repositoryText(it.toString(), REPO_INFO_TIMEOUT_SECONDS)) }
    }

    private suspend fun repositoryText(url: String, timeoutSeconds: Long? = null): String {
        val call = networkHelper.client.newCall(repositoryIndexRequest(url))
        timeoutSeconds?.let { call.timeout().timeout(it, TimeUnit.SECONDS) }
        return call.awaitSuccess().use { res ->
            res.body.source().capRepositoryIndex().asResponseBody(res.body.contentType()).string()
        }
    }
}

/**
 * Normalize a plugin URL so equality compares predictably across the install/uninstall surface.
 * Registry-emitted URLs leave reserved path characters like `[` and `]` literal, where pasted URLs had
 * them percent-encoded. Both fetch fine, but `entry.url in installedPluginUrls` is exact string
 * equality, so the registry form missed against a stored encoded one. Forcing `[` and `]` to their
 * percent forms collapses the only mismatch observed.
 */
fun canonicalizePluginUrl(url: String): String =
    url.replace("[", "%5B").replace("]", "%5D")

/** The plugin list is already in hand by then, so a repo's name and icon may not hold it back for long. */
private const val REPO_INFO_TIMEOUT_SECONDS = 5L

/** How long a failed plugin waits before an on-open pass loads it again. */
private const val RETRY_FAILED_AFTER_MS = 60_000L
