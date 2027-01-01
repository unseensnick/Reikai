package reikai.novel.download

import android.content.Context
import com.hippo.unifile.UniFile
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import logcat.LogPriority
import mihon.core.metro.AppCoroutineScope
import reikai.domain.download.ChapterFileGuard
import reikai.domain.download.DownloadIndexRules
import reikai.domain.download.DownloadReservations
import reikai.domain.download.UnsavedIndexMark
import reikai.domain.library.StoredType
import reikai.domain.novel.model.Novel
import reikai.domain.novel.model.NovelChapter
import reikai.storage.listOrNull
import reikai.storage.recoverInFlightRenames
import reikai.util.writeTextWhole
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.download.service.DownloadPreferences
import tachiyomi.domain.storage.service.StorageManager
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.seconds

/**
 * Index of which novel chapters are downloaded, derived from a disk scan rather than a DB flag, mirroring the manga
 * [eu.kanade.tachiyomi.data.download.DownloadCache]: disk is the source of truth, and the index is saved between
 * launches so a start does not rescan. Queries answer from the possibly-stale tree synchronously and kick a background
 * [renew] once [DownloadIndexRules.isStale], which rescans and emits [changes]: eventually consistent, like the manga
 * cache.
 */
@Inject
@SingleIn(AppScope::class)
class NovelDownloadCache(
    @AppCoroutineScope private val scope: CoroutineScope,
    private val context: Context,
    private val storageManager: StorageManager,
    private val provider: NovelDownloadProvider,
    private val downloadPreferences: DownloadPreferences,
    fileGuard: ChapterFileGuard,
) {

    @Volatile
    private var reservations: DownloadReservations? = null

    private val _changes = Channel<Unit>(Channel.UNLIMITED)
    val changes = _changes.receiveAsFlow()
        .onStart { emit(Unit) }
        .shareIn(scope, SharingStarted.Lazily, 1)

    /** source key ([NovelDownloadProvider.sourceFolderKey]) -> (novel dir -> chapter file names). Copy-on-write. */
    @Volatile
    private var tree: Map<String, Map<String, Files>> = emptyMap()

    @Volatile
    private var lastRenew = 0L

    private val renewing = AtomicBoolean(false)

    // Bumped by invalidate, so a scan that read the disk before it knows to scan again.
    private val invalidations = AtomicInteger(0)

    /** Serializes tree edits so a mutator and a renew can't clobber each other's read-modify-write. */
    private val mutex = Mutex()

    private val _isInitializing = MutableStateFlow(false)

    /** True while a first scan builds an index from nothing, as the manga cache reports it. */
    val isInitializing: StateFlow<Boolean> = _isInitializing
        .debounce(1.seconds) // Don't notify if it finishes quickly enough
        .stateIn(scope, SharingStarted.WhileSubscribed(), false)

    private val indexFile: File get() = File(context.cacheDir, INDEX_FILE)

    private val unsaved = UnsavedIndexMark(File(context.cacheDir, "novel_dl_index_unsaved"))

    private var saveJob: Job? = null
    private val initialIndex: Job
    private val initialScan: Job

    init {
        fileGuard.reservations(StoredType.NOVELS).onEach {
            reservations = it
            _changes.trySend(Unit)
        }.launchIn(scope)
        // Re-scan when the storage location moves: the files relocate under the new root.
        storageManager.changes.onEach { invalidate() }.launchIn(scope)
        // Only an index with nothing saved waits for a scan. A saved one answers while it is scanned again.
        initialIndex = scope.launch {
            restoreIndex()
            if (lastRenew == 0L) renew()
        }
        initialScan = scope.launch {
            initialIndex.join()
            if (isStale()) renew()
        }
    }

    /** Throw the index away and rescan, for a restore or the Settings action that asks for it. */
    fun invalidate() {
        invalidations.incrementAndGet()
        provider.dropFolderMap()
        lastRenew = 0L
        // Deleted on the scope, as the manga cache does, so a caller on the main thread never touches the disk
        scope.launch {
            indexFile.delete()
            renew()
        }
    }

    fun isChapterDownloaded(source: String, title: String, chapterName: String, chapterUrl: String): Boolean {
        renewIfStale()
        val key = provider.sourceFolderKey(source)
        val folder = provider.novelDirName(title)
        val files = tree[key]?.get(folder) ?: return false
        val reserved = reservations?.forTitle(key, folder) ?: return false
        return DownloadReservations.matches(
            provider.validChapterFileNames(chapterName, chapterUrl),
            files.names,
            reserved,
            files.unfinished,
        )
    }

    /**
     * Ids of the [chapters] that are downloaded, all assumed to belong to [novel]. Resolves the novel's
     * source/title folder once (only the per-chapter file-name check remains), so a long chapter list
     * doesn't recompute the constant folder names per chapter as a `isChapterDownloaded`-per-chapter loop
     * would. Result is identical to filtering with [isChapterDownloaded].
     */
    fun downloadedChapterIds(novel: Novel, chapters: List<NovelChapter>): Set<Long> {
        return matchingChapterIds(novel, chapters, reservations ?: return emptySet())
    }

    // Search and export take one snapshot. A later badge update cannot repair an empty book.
    internal suspend fun awaitInitialIndex() {
        initialScan.join()
        if (reservations == null) changes.first { reservations != null }
    }

    // The queue checks ownership against live rows. A delayed badge update must never cause a second fetch.
    internal suspend fun indexedChapterIds(novel: Novel, chapters: List<NovelChapter>): Set<Long> {
        initialIndex.join()
        return matchingChapterIds(novel, chapters, null)
    }

    private fun matchingChapterIds(
        novel: Novel,
        chapters: List<NovelChapter>,
        exclusions: DownloadReservations?,
    ): Set<Long> {
        if (chapters.isEmpty()) return emptySet()
        renewIfStale()
        val key = provider.sourceFolderKey(novel.source)
        val folder = provider.novelDirName(novel.title)
        val files = tree[key]?.get(folder) ?: return emptySet()
        val reserved = exclusions?.forTitle(key, folder).orEmpty()
        return chapters
            .filter { ch ->
                DownloadReservations.matches(
                    provider.validChapterFileNames(ch.name, ch.url),
                    files.names,
                    reserved,
                    files.unfinished,
                )
            }
            .mapTo(HashSet()) { it.id }
    }

    fun getDownloadCount(novel: Novel): Int {
        renewIfStale()
        return tree[provider.sourceFolderKey(novel.source)]?.get(provider.novelDirName(novel.title))?.names?.size ?: 0
    }

    /** Optimistically record a just-written chapter so the UI reflects it without waiting for a scan. */
    fun addChapter(novel: Novel, chapter: NovelChapter) = addChapter(novel, provider.chapterFileName(chapter))

    internal fun addChapter(novel: Novel, file: String) {
        val source = provider.sourceFolderKey(novel.source)
        val novelDir = provider.novelDirName(novel)
        scope.launch {
            mutex.withLock {
                tree = tree.mutateSource(source) { novels -> novels.editNovel(novelDir, file) { it.add(file) } }
            }
            notifyChanges()
        }
    }

    /**
     * Optimistically drop just-deleted [chapters], all [novel]'s, pruning now-empty novel / source dirs. One
     * edit and one change for the batch, as Mihon's DownloadCache.removeChapters, since each change rebuilds
     * the novel's page and the library.
     */
    fun removeChapters(novel: Novel, chapters: List<NovelChapter>) {
        val source = provider.sourceFolderKey(novel.source)
        val novelDir = provider.novelDirName(novel)
        val names = chapters.flatMapTo(HashSet()) { provider.validChapterFileNames(it) }
        scope.launch {
            mutex.withLock {
                tree = tree.mutateSource(source) { novels -> novels.editNovel(novelDir) { it.removeAll(names) } }
            }
            notifyChanges()
        }
    }

    /** Drop a whole novel's downloads from the index (its dir was deleted). */
    fun removeNovel(novel: Novel) {
        val source = provider.sourceFolderKey(novel.source)
        val novelDir = provider.novelDirName(novel)
        scope.launch {
            mutex.withLock {
                tree = tree.mutateSource(source) { novels -> novels.remove(novelDir) }
            }
            notifyChanges()
        }
    }

    /** Follow a chapter's on-disk rename in the index: drop the old file name, add the new one. */
    fun renameChapter(novel: Novel, oldChapter: NovelChapter, newChapter: NovelChapter) {
        val source = provider.sourceFolderKey(novel.source)
        val novelDir = provider.novelDirName(novel)
        val oldNames = provider.validChapterFileNames(oldChapter).toSet()
        val newName = provider.chapterFileName(newChapter)
        scope.launch {
            mutex.withLock {
                tree = tree.mutateSource(source) { novels ->
                    if (novelDir !in novels) return@mutateSource
                    novels.editNovel(novelDir) { files ->
                        files.removeAll(oldNames)
                        files.add(newName)
                    }
                }
            }
            notifyChanges()
        }
    }

    /** Follow a novel's folder rename in the index. */
    fun renameNovel(novel: Novel, newTitle: String) {
        val source = provider.sourceFolderKey(novel.source)
        val oldDir = provider.novelDirName(novel)
        val newDir = provider.novelDirName(newTitle)
        scope.launch {
            mutex.withLock {
                tree = tree.mutateSource(source) { novels -> novels.remove(oldDir)?.let { novels[newDir] = it } }
            }
            notifyChanges()
        }
    }
    private fun isStale(): Boolean {
        val renewHours = downloadPreferences.downloadIndexRenewHours.get()
        return DownloadIndexRules.isStale(lastRenew, System.currentTimeMillis(), renewHours)
    }

    private fun renewIfStale() {
        if (initialIndex.isCompleted && !renewing.get() && isStale()) {
            scope.launch { renew() }
        }
    }

    /** Full disk scan: rebuild the tree from what is actually on disk. */
    private suspend fun renew() {
        // A scan already running rescans on its own if an invalidate lands meanwhile.
        if (!renewing.compareAndSet(false, true)) return
        // The provider's source folders are read again too, so a folder added or deleted outside the app is seen
        provider.dropFolderMap()
        val scannedAt = invalidations.get()
        try {
            if (lastRenew == 0L) _isInitializing.value = true
            // Held across the scan, as Mihon's renewCache holds its lock: an edit made mid-scan waits and
            // lands on the new tree, where the swap would otherwise overwrite it with the older listing.
            val current = mutex.withLock {
                val listed = storageManager.getNovelDownloadsDirectory()?.listOrNull(context)
                val scanned = scan(listed.orEmpty())
                // Scanned before an invalidate: the root it read may be the old one, so keep nothing.
                if (invalidations.get() != scannedAt) return@withLock false
                tree = scanned
                lastRenew = DownloadIndexRules.stamp(System.currentTimeMillis(), reached = listed != null)
                true
            }
            if (current) notifyChanges()
        } finally {
            _isInitializing.value = false
            renewing.set(false)
        }
        // An invalidate that arrived during the scan, or just after it, found the flag held and gave up.
        if (invalidations.get() != scannedAt) scope.launch { renew() }
    }

    private fun scan(listed: List<UniFile>): Map<String, Map<String, Files>> = buildMap {
        // A source or novel folder a killed case-only rename left in flight is put back before it is read.
        sourceFoldersById(recoverInFlightRenames(listed))
            .forEach { (key, sourceDir) ->
                val novels = buildMap<String, Files> {
                    recoverInFlightRenames(sourceDir.listFiles().orEmpty().toList())
                        .filter { it.isDirectory && !it.name.isNullOrBlank() }
                        .forEach { novelDir ->
                            val unfinished = mutableSetOf<String>()
                            val files = provider.recoveredFiles(novelDir)
                                .mapNotNull { it.name }
                                .filter { DownloadIndexRules.index(it, unfinished) }
                                .toSet()
                            if (files.isNotEmpty() || unfinished.isNotEmpty()) {
                                put(novelDir.name!!, Files(files, unfinished.ifEmpty { emptySet() }))
                            }
                        }
                }
                if (novels.isNotEmpty()) put(key, novels)
            }
    }

    private suspend fun restoreIndex() {
        // v1 keyed each source by its folder's full name, which no lookup asks by any more
        File(context.cacheDir, OLD_INDEX_FILE).takeIf { it.exists() }?.delete()
        // v2 omitted interrupted writes, so a manual index also needs a fresh listing once.
        File(context.cacheDir, "novel_dl_index_v2.json").takeIf { it.exists() }?.delete()
        val saved = try {
            indexFile.takeIf { it.exists() }?.readText()?.let { json.decodeFromString<SavedIndex>(it) }
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e) { "Failed to read the novel download index" }
            indexFile.delete()
            null
        } ?: return
        mutex.withLock {
            // A write that landed first is newer than anything saved.
            if (lastRenew == 0L && tree.isEmpty()) {
                tree = saved.sources
                // A change the app was killed before saving is only on the disk, so it is read again
                lastRenew = if (unsaved.isSet) 0L else saved.lastRenew
            }
        }
        _changes.send(Unit)
    }

    private fun notifyChanges() {
        _changes.trySend(Unit)
        saveIndex()
    }

    /**
     * Written a second after the last change, so a burst of downloads writes once. Synchronized, since changes
     * arrive from several IO threads and two unguarded swaps would leave a job nothing cancels.
     */
    @Synchronized
    private fun saveIndex() {
        saveJob?.cancel()
        saveJob = scope.launch {
            val change = unsaved.changed()
            delay(1.seconds)
            val snapshot = SavedIndex(tree, lastRenew)
            try {
                indexFile.writeTextWhole(json.encodeToString(snapshot))
                unsaved.saved(change)
            } catch (e: Exception) {
                logcat(LogPriority.ERROR, e) { "Failed to write the novel download index" }
            }
        }
    }

    /**
     * The tree with [source]'s novels edited by [block]. Only that source's map is copied, and only the sets
     * [editNovel] touches: the tree is never edited in place, so everything else can be shared. A source left
     * empty is dropped.
     */
    private inline fun Map<String, Map<String, Files>>.mutateSource(
        source: String,
        block: (MutableMap<String, Files>) -> Unit,
    ): Map<String, Map<String, Files>> {
        val novels = this[source].orEmpty().toMutableMap()
        block(novels)
        return toMutableMap().apply { if (novels.isEmpty()) remove(source) else put(source, novels) }
    }

    /** [dir]'s file names edited by [block] on a copy, so a set the tree shares is never changed. Dropped once empty. */
    private inline fun MutableMap<String, Files>.editNovel(
        dir: String,
        published: String? = null,
        block: (MutableSet<String>) -> Unit,
    ) {
        val previous = this[dir]
        val names = previous?.names.orEmpty().toMutableSet().also(block)
        val partials = previous?.unfinished.orEmpty()
        val unfinished = if (published != null && partials.isNotEmpty()) partials - published.lowercase() else partials
        if (names.isEmpty() && unfinished.isEmpty()) remove(dir) else put(dir, Files(names, unfinished))
    }

    @Serializable
    private data class Files(val names: Set<String>, val unfinished: Set<String> = emptySet())

    @Serializable
    private data class SavedIndex(
        val sources: Map<String, Map<String, Files>> = emptyMap(),
        val lastRenew: Long = 0L,
    )

    private companion object {
        const val INDEX_FILE = "novel_dl_index_v3.json"
        const val OLD_INDEX_FILE = "novel_dl_index_v1.json"
        val json = Json { ignoreUnknownKeys = true }
    }
}
