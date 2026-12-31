package reikai.novel.source

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.extension.ExtensionManager
import eu.kanade.tachiyomi.extension.model.Extension
import eu.kanade.tachiyomi.source.CatalogueSource
import eu.kanade.tachiyomi.source.Source
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import logcat.LogPriority
import mihon.core.metro.AppCoroutineScope
import reikai.domain.novel.LnSourceIdentity
import reikai.domain.novel.NovelPreferences
import reikai.domain.novel.identity
import reikai.domain.novel.resolveSourceIdentity
import reikai.novel.install.LnPluginInstaller
import reikai.novel.source.ireader.IReaderNovelSource
import reikai.novel.source.ireader.IReaderSourceHolder
import reikai.util.runCatchingCancellable
import tachiyomi.core.common.util.system.logcat

/**
 * In-memory registry of installed [NovelSource]s, keyed by `source.id`, over both kinds: LNReader
 * plugins and the catalogues of novel extension apps.
 *
 * The apps it follows itself, as the manga registry follows its extensions. The plugins it cannot,
 * because they have to be fetched and evaluated, so nothing loads them until something asks.
 * [ensureLoaded] is that ask.
 */
@Inject
@SingleIn(AppScope::class)
class NovelSourceManager(
    @AppCoroutineScope private val scope: CoroutineScope,
    // Deferred because the installer registers back into this map, so the two are a cycle; Metro cuts
    // it at the deferred parameter, the same way ReikaiBindings cuts the merge managers' propagator edge.
    private val installer: () -> LnPluginInstaller,
    private val extensionManager: ExtensionManager,
    private val prefs: NovelPreferences,
    // The graph hands the local source; a test building a manager by hand starts with none.
    builtIn: List<NovelSource> = emptyList(),
) {

    private val sourcesFlow = MutableStateFlow(builtIn.associateBy { it.id })

    val sources: Flow<List<NovelSource>> = sourcesFlow.map { it.values.toList() }

    /**
     * [sources] from after a first [ensureLoaded], for a screen that shows whether a source is installed:
     * the registry starts empty, which reads as every plugin missing. A failed load still emits what loaded.
     */
    fun loadedSources(): Flow<List<NovelSource>> = flow {
        val _ = runCatchingCancellable { ensureLoaded() }
        emitAll(sources)
    }

    /** Completes once the installed apps have been registered for the first time. */
    private val appsRegistered = CompletableDeferred<Unit>()

    private val seenMutex = Mutex()

    init {
        scope.launch {
            extensionManager.loadedNovelExtensionsFlow.collect { extensions ->
                try {
                    registerApps(extensions)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    logcat(LogPriority.ERROR, e) { "Could not register the novel extension apps" }
                } finally {
                    // Released whatever happened, or every source lookup would wait on it forever.
                    appsRegistered.complete(Unit)
                }
            }
        }
    }

    /** Load every installed plugin that is not registered yet, retrying any that failed, and wait for
     *  the app sources. Retries happen only where a screen opens or a run starts, through this or the
     *  installer's own `ensureLoaded` (a lookup awaits the apps either way); a lookup never retries. */
    suspend fun ensureLoaded() {
        installer().ensureLoaded()
        appsRegistered.await()
    }

    private suspend fun awaitFirstLoad() {
        installer().awaitFirstLoad()
        appsRegistered.await()
    }

    /**
     * Whether the first plugin load and the apps' registration have both finished, without starting the
     * load: before then a source missing from [sources] may only not have loaded yet.
     */
    val firstLoadDone: Flow<Boolean> = combine(
        flow { emitAll(installer().firstLoadDone) },
        flow {
            emit(false)
            appsRegistered.await()
            emit(true)
        },
    ) { plugins, apps -> plugins && apps }
        .distinctUntilChanged()

    private val builtInIds = builtIn.mapTo(HashSet()) { it.id }

    /** Throws for a built-in source's id, which a plugin registered under it would replace. */
    fun requireRegistrable(id: String) {
        check(id !in builtInIds) { "A source cannot use the id $id" }
    }

    fun register(source: NovelSource) {
        requireRegistrable(source.id)
        sourcesFlow.update { it + (source.id to source) }
    }

    fun unregister(id: String) {
        if (id in builtInIds) return
        sourcesFlow.update { it - id }
    }

    /**
     * Awaits the first plugin load before answering, so a read before any load gets a slow answer
     * rather than a wrong one, and never retries a failed plugin, as the manga registry awaits its
     * first extension scan once (mihonapp/mihon#3869). Runs once per novel of an update and per
     * chapter of a download, so a retry here would cost a plugin load each time.
     */
    suspend fun get(id: String): NovelSource? {
        awaitFirstLoad()
        return sourcesFlow.value[id]
    }

    /**
     * Whether [id] is installed, loaded or not, where [get] answers only for one that loaded: a plugin whose load
     * failed comes back at its next try, and an app may be waiting to be trusted, so neither is gone. An app that is
     * not loaded names no sources, so what the source was last loaded from ([LnSourceIdentity.origin]) says whether it
     * is that app's; with no such record it may be any's.
     */
    suspend fun hasInstalled(id: String): Boolean {
        if (get(id) != null) return true
        val origin = prefs.seenNovelSources().get()[id]?.origin
        if (!isNovelAppSourceId(id)) return installer().hasInstalled(id, origin)
        return extensionManager.getNotLoadedNovelExtensions().any { origin == null || it.pkgName == origin }
    }

    /**
     * A source's name: its own, else the one it had when last seen installed, else its id, as a manga
     * stub keeps the name it was stored with. Never loads the plugins: every install and load records the
     * name, so a caller wanting only that (a backup, a library search) does not evaluate them all.
     */
    suspend fun nameOf(id: String): String = identityOf(id).name

    /** A source's language by the same rule, blank when neither it nor its seen record names one, as a
     *  manga stub keeps the language it was stored with. */
    suspend fun langOf(id: String): String = identityOf(id).lang.orEmpty().toLangCode()

    /**
     * A source's name, icon and language by [resolveSourceIdentity], without loading the plugins. The seen
     * record is a JSON preference decoded on every read, and the library names every row's source, so it
     * is read only for a source that is not installed, the one case it can decide.
     */
    suspend fun identityOf(id: String): LnSourceIdentity {
        val installed = getWithoutPlugins(id)?.identity()
        val seen = if (installed == null) prefs.seenNovelSources().get()[id] else null
        return resolveSourceIdentity(id, installed, seen)
    }

    /** A registered source without loading the plugins first: for a caller only an app's source or an
     *  already loaded plugin serves, as [nameOf] is. */
    suspend fun getWithoutPlugins(id: String): NovelSource? {
        appsRegistered.await()
        return sourcesFlow.value[id]
    }

    suspend fun getAll(): List<NovelSource> {
        awaitFirstLoad()
        return sourcesFlow.value.values.toList()
    }

    /**
     * Merges each source's identity into the record kept after it is removed, which is how a novel whose
     * source was uninstalled still shows a name. One lock for both kinds, since each rewrites the map.
     */
    suspend fun rememberSeen(identities: Map<String, LnSourceIdentity>) {
        if (identities.isEmpty()) return
        seenMutex.withLock {
            val current = prefs.seenNovelSources().get()
            val updated = current + identities
            if (updated != current) prefs.seenNovelSources().set(updated)
        }
    }

    /**
     * The records a restored backup carries, for sources this device has no record of, so a novel whose
     * source is not installed shows that name, as a restored manga's stub source does. A record already
     * here is left alone, since the backup may be someone else's and this device's was seen first-hand.
     */
    suspend fun rememberBackedUp(records: Map<String, LnSourceIdentity>) {
        seenMutex.withLock {
            val current = prefs.seenNovelSources().get()
            val absent = records.filter { (id, record) -> record.name.isNotBlank() && id !in current }
            if (absent.isNotEmpty()) prefs.seenNovelSources().set(current + absent)
        }
    }

    /** The loaded apps' catalogues replace the ones registered before, keeping any that did not change. */
    private suspend fun registerApps(extensions: List<Extension.Loaded>) {
        val registered = sourcesFlow.value.values.filterIsInstance<AppNovelSource>().associateBy { it.id }
        val apps = mutableMapOf<String, String>()
        val adapters = extensions.flatMap { extension ->
            extension.sources.mapNotNull { source ->
                val id = extension.kind.novelSourceId(source.id) ?: return@mapNotNull null
                apps[id] = extension.pkgName
                val catalogue = (source as? IReaderSourceHolder)?.source ?: source
                registered[id]?.takeIf { it.appSource === catalogue }
                    // One catalogue failing to build must not keep the app's others out.
                    ?: runCatching { adapterFor(source, extension) }
                        .onFailure { logcat(LogPriority.ERROR, it) { "Could not load ${extension.pkgName}" } }
                        .getOrNull()
            }
        }
        sourcesFlow.update { current ->
            current.filterValues { it !is AppNovelSource } + adapters.associateBy { it.id }
        }
        // The icon is left out: its address names the app, and dies with it.
        rememberSeen(
            adapters.associate {
                it.id to LnSourceIdentity(name = it.name, lang = it.lang, site = it.site, origin = apps[it.id])
            },
        )
    }

    // Each app kind's catalogue in its own adapter; anything else in an app's list is not a novel catalogue.
    private fun adapterFor(source: Source, extension: Extension.Loaded): AppNovelSource? = when (source) {
        is IReaderSourceHolder -> IReaderNovelSource(source.source, extension)
        is CatalogueSource -> TachiyomiNovelSource(source, extension)
        else -> null
    }
}
