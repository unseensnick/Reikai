package eu.kanade.tachiyomi.data.download

import android.content.Context
import android.util.AtomicFile
import androidx.core.net.toUri
import androidx.core.util.writeBytes
import com.hippo.unifile.UniFile
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.source.Source
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Contextual
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromByteArray
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encodeToByteArray
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.modules.SerializersModule
import kotlinx.serialization.protobuf.ProtoBuf
import logcat.LogPriority
import mihon.core.metro.AppCoroutineScope
import reikai.domain.download.ChapterFileGuard
import reikai.domain.download.DownloadIndexRules
import reikai.domain.download.DownloadReservations
import reikai.domain.download.UnsavedIndexMark
import reikai.domain.library.StoredType
import reikai.storage.listOrNull
import reikai.storage.recoverInFlightRenames
import tachiyomi.core.common.storage.extension
import tachiyomi.core.common.storage.nameWithoutExtension
import tachiyomi.core.common.util.lang.launchIO
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.download.service.DownloadPreferences
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.domain.storage.service.StorageManager
import java.io.File
import kotlin.time.Duration.Companion.seconds

/**
 * Cache where we dump the downloads directory from the filesystem. This class is needed because
 * directory checking is expensive and it slows down the app. The cache is invalidated by the time
 * set in [DownloadPreferences.downloadIndexRenewHours] as we don't have any control over the filesystem
 * and the user can delete the folders at any time without the app noticing.
 * RK: the interval is a setting, read through DownloadIndexRules, which the novel download index shares.
 */
@Inject
@SingleIn(AppScope::class)
class DownloadCache(
    @AppCoroutineScope private val scope: CoroutineScope,
    private val context: Context,
    private val provider: DownloadProvider,
    private val sourceManager: SourceManager,
    private val storageManager: StorageManager,
    private val downloadPreferences: DownloadPreferences, // RK
    fileGuard: ChapterFileGuard, // RK
) {

    // RK -->
    @Volatile
    private var reservations: DownloadReservations? = null
    // RK <--

    private val _changes: Channel<Unit> = Channel(Channel.UNLIMITED)
    val changes = _changes.receiveAsFlow()
        .onStart { emit(Unit) }
        .shareIn(scope, SharingStarted.Lazily, 1)

    // RK: renewInterval moved to DownloadPreferences.downloadIndexRenewHours, read by DownloadIndexRules.isStale

    /**
     * The last time the cache was refreshed.
     */
    private var lastRenew = 0L
    private var renewalJob: Job? = null
    private val initJob: Job

    private val _isInitializing = MutableStateFlow(false)
    val isInitializing = _isInitializing
        .debounce(1.seconds) // Don't notify if it finishes quickly enough
        .stateIn(scope, SharingStarted.WhileSubscribed(), false)

    private val diskCacheFile: AtomicFile
        get() = AtomicFile(File(context.cacheDir, "dl_index_cache_v3"))

    private val unsaved = UnsavedIndexMark(File(context.cacheDir, "dl_index_unsaved")) // RK

    private val protoBuf = ProtoBuf {
        serializersModule = SerializersModule {
            // Registered as non-null, but decodes an unresolvable uri to null so only that dir is dropped
            @Suppress("UNCHECKED_CAST")
            contextual(UniFile::class, UniFileAsStringSerializer(context) as KSerializer<UniFile>)
        }
    }

    private val rootDownloadsDirMutex = Mutex()

    @Volatile
    private var rootDownloadsDir = RootDirectory(null)

    init {
        // Attempt to read cache file
        initJob = scope.launchIO {
            rootDownloadsDirMutex.withLock {
                try {
                    if (diskCacheFile.baseFile.exists()) {
                        val diskCache = diskCacheFile.openRead().use {
                            protoBuf.decodeFromByteArray<RootDirectory>(it.readBytes())
                        }
                        // RK --> the index saves a folder several source ids share once per id, so they are linked
                        // to one entry again, as renewCache links them, or a change through one id misses the other.
                        // Copies that disagree were saved before addChapter linked them; neither can be trusted (a
                        // union would bring back a chapter deleted through the other id), so the index is rescanned.
                        val linked = diskCache.sourceDirs.linkedByFolder({ it.dir?.uri }, SourceDirectory::sameAs)
                        if (linked != null) {
                            diskCache.sourceDirs = linked
                            rootDownloadsDir = diskCache
                            // Take the persisted scan time rather than treating a restore as a
                            // fresh scan. Upstream sets this to now, which restarts the renew window on
                            // every launch, so an app opened more often than the renew interval never
                            // re-scans and never notices folders deleted outside it. An index written
                            // before this field existed decodes as 0, which renews once on first launch.
                            // A change the app was killed before saving is only on the disk, so it is read again too.
                            // The index itself forgets its time too, or a save landing before that read would clear
                            // the mark and keep the old time, and the next start would trust it.
                            if (!diskCache.tracksPartials || unsaved.isSet) diskCache.lastRenew = 0L
                            lastRenew = diskCache.lastRenew
                        }
                        // RK <--
                    }
                } catch (e: Throwable) {
                    logcat(LogPriority.ERROR, e) { "Failed to initialize from disk cache" }
                    diskCacheFile.delete()
                }
            }
        }

        // RK -->
        fileGuard.reservations(StoredType.MANGA).onEach {
            reservations = it
            _changes.trySend(Unit)
        }.launchIn(scope)
        // RK <--
        storageManager.changes
            .onEach { invalidateCache() }
            .launchIn(scope)
    }

    /**
     * Returns the ids of the downloaded chapters among the given chapters of one manga.
     *
     * @param chapters the chapters to query, all of the same manga.
     * @param mangaTitle the title of the manga to query.
     * @param sourceId the id of the source of the chapters.
     */
    fun getDownloadedChapterIds(chapters: List<Chapter>, mangaTitle: String, sourceId: Long): Set<Long> {
        renewCache()

        // RK -->
        val folder = provider.getMangaDirName(mangaTitle)
        val mangaDir = rootDownloadsDir.sourceDirs[sourceId]?.mangaDirs?.get(folder)
        if (mangaDir == null || mangaDir.chapterDirs.isEmpty()) return emptySet()
        val reserved = reservations?.forTitle(sourceId.toString(), folder) ?: return emptySet()
        return chapters
            .filter { chapter ->
                val names = provider.getValidChapterDirNames(chapter.name, chapter.scanlator, chapter.url)
                DownloadReservations.matches(names, mangaDir.chapterDirs, reserved, mangaDir.unfinished)
            }
            // RK <--
            .mapTo(HashSet()) { it.id }
    }

    /**
     * Returns true if the chapter is downloaded.
     *
     * @param chapterName the name of the chapter to query.
     * @param chapterScanlator scanlator of the chapter to query
     * @param chapterUrl the url of the chapter to query
     * @param mangaTitle the title of the manga to query.
     * @param sourceId the id of the source of the chapter.
     */
    fun isChapterDownloaded(
        chapterName: String,
        chapterScanlator: String?,
        chapterUrl: String,
        mangaTitle: String,
        sourceId: Long,
    ): Boolean {
        renewCache()

        val sourceDir = rootDownloadsDir.sourceDirs[sourceId]
        if (sourceDir != null) {
            // RK -->
            val folder = provider.getMangaDirName(mangaTitle)
            val mangaDir = sourceDir.mangaDirs[folder] ?: return false
            val reserved = reservations?.forTitle(sourceId.toString(), folder) ?: return false
            val names = provider.getValidChapterDirNames(chapterName, chapterScanlator, chapterUrl)
            return DownloadReservations.matches(names, mangaDir.chapterDirs, reserved, mangaDir.unfinished)
            // RK <--
        }
        return false
    }

    /**
     * Returns the amount of downloaded chapters.
     */
    fun getTotalDownloadCount(): Int {
        renewCache()

        // The disk index stores a folder shared by several ids once per id
        return rootDownloadsDir.sourceDirs.values.distinctBy { it.dir?.uri }.sumOf { sourceDir ->
            sourceDir.mangaDirs.values.sumOf { mangaDir ->
                mangaDir.chapterDirs.size
            }
        }
    }

    /**
     * Returns the amount of downloaded chapters for a manga.
     *
     * @param manga the manga to check.
     */
    fun getDownloadCount(manga: Manga): Int {
        renewCache()

        val sourceDir = rootDownloadsDir.sourceDirs[manga.source]
        if (sourceDir != null) {
            val mangaDir = sourceDir.mangaDirs[provider.getMangaDirName(manga.title)]
            if (mangaDir != null) {
                return mangaDir.chapterDirs.size
            }
        }
        return 0
    }

    /**
     * Returns the amount of downloaded chapters for each of the given manga, keyed by manga id.
     *
     * @param manga the manga to check.
     */
    fun getDownloadCounts(manga: List<Manga>): Map<Long, Int> {
        renewCache()

        val sourceDirs = rootDownloadsDir.sourceDirs
        return manga.associate {
            val mangaDirs = sourceDirs[it.source]?.mangaDirs
            // Building the directory name is the costly part, so it's skipped for sources without downloads
            val mangaDir = if (mangaDirs.isNullOrEmpty()) {
                null
            } else {
                mangaDirs[provider.getMangaDirName(it.title)]
            }
            it.id to (mangaDir?.chapterDirs?.size ?: 0)
        }
    }

    /**
     * Adds a chapter that has just been download to this cache.
     *
     * @param chapterDirName the downloaded chapter's directory name.
     * @param mangaUniFile the directory of the manga.
     * @param manga the manga of the chapter.
     */
    suspend fun addChapter(chapterDirName: String, mangaUniFile: UniFile, manga: Manga) {
        rootDownloadsDirMutex.withLock {
            // Retrieve the cached source directory or cache a new one
            var sourceDir = rootDownloadsDir.sourceDirs[manga.source]
            if (sourceDir == null) {
                val source = sourceManager.get(manga.source) ?: return
                val sourceUniFile = provider.findSourceDir(source) ?: return
                // RK: a source sharing another's folder takes that one's entry, as renewCache links them
                sourceDir = rootDownloadsDir.sourceDirs.values.firstOrNull { it.dir?.uri == sourceUniFile.uri }
                    ?: SourceDirectory(sourceUniFile)
                rootDownloadsDir.sourceDirs += manga.source to sourceDir
            }

            // Retrieve the cached manga directory or cache a new one
            val mangaDirName = provider.getMangaDirName(manga.title)
            var mangaDir = sourceDir.mangaDirs[mangaDirName]
            if (mangaDir == null) {
                mangaDir = MangaDirectory(mangaUniFile)
                sourceDir.mangaDirs += mangaDirName to mangaDir
            }

            // Save the chapter directory
            mangaDir.chapterDirs += chapterDirName
            mangaDir.unfinished -= chapterDirName.lowercase() // RK: the in-flight folder was just published
        }

        notifyChanges()
    }

    /**
     * Removes a chapter that has been deleted from this cache.
     *
     * @param chapter the chapter to remove.
     * @param manga the manga of the chapter.
     */
    suspend fun removeChapter(chapter: Chapter, manga: Manga) {
        rootDownloadsDirMutex.withLock {
            val sourceDir = rootDownloadsDir.sourceDirs[manga.source] ?: return
            val mangaDir = sourceDir.mangaDirs[provider.getMangaDirName(manga.title)] ?: return
            mangaDir.chapterDirs -=
                provider.getValidChapterDirNames(chapter.name, chapter.scanlator, chapter.url).toSet()
        }

        notifyChanges()
    }

    /**
     * Removes a list of chapters that have been deleted from this cache.
     *
     * @param chapters the list of chapter to remove.
     * @param manga the manga of the chapter.
     */
    suspend fun removeChapters(chapters: List<Chapter>, manga: Manga) {
        rootDownloadsDirMutex.withLock {
            val sourceDir = rootDownloadsDir.sourceDirs[manga.source] ?: return
            val mangaDir = sourceDir.mangaDirs[provider.getMangaDirName(manga.title)] ?: return
            mangaDir.chapterDirs -= chapters
                .flatMap { provider.getValidChapterDirNames(it.name, it.scanlator, it.url) }
                .toSet()
        }

        notifyChanges()
    }

    /**
     * Removes a manga that has been deleted from this cache.
     *
     * @param manga the manga to remove.
     */
    suspend fun removeManga(manga: Manga) {
        rootDownloadsDirMutex.withLock {
            val sourceDir = rootDownloadsDir.sourceDirs[manga.source] ?: return
            val mangaDirName = provider.getMangaDirName(manga.title)
            if (sourceDir.mangaDirs.containsKey(mangaDirName)) {
                sourceDir.mangaDirs -= mangaDirName
            }
        }

        notifyChanges()
    }

    /**
     * Renames a manga in this cache.
     *
     * @param manga the manga being renamed.
     * @param mangaUniFile the manga's new directory.
     * @param newTitle the manga's new title.
     */
    suspend fun renameManga(manga: Manga, mangaUniFile: UniFile, newTitle: String) {
        rootDownloadsDirMutex.withLock {
            val sourceDir = rootDownloadsDir.sourceDirs[manga.source] ?: return
            val oldMangaDirName = provider.getMangaDirName(manga.title)
            val unfinished = sourceDir.mangaDirs[oldMangaDirName]?.unfinished.orEmpty() // RK
            var oldChapterDirs: Set<String>? = null
            // Save the old name's cached chapter dirs
            if (sourceDir.mangaDirs.containsKey(oldMangaDirName)) {
                oldChapterDirs = sourceDir.mangaDirs[oldMangaDirName]?.chapterDirs
                sourceDir.mangaDirs -= oldMangaDirName
            }

            // Retrieve/create the cached manga directory for new name
            val newMangaDirName = provider.getMangaDirName(newTitle)
            var mangaDir = sourceDir.mangaDirs[newMangaDirName]
            if (mangaDir == null) {
                mangaDir = MangaDirectory(mangaUniFile)
                sourceDir.mangaDirs += newMangaDirName to mangaDir
            }

            mangaDir.unfinished += unfinished // RK
            // Add the old chapters to new name's cache
            if (!oldChapterDirs.isNullOrEmpty()) {
                mangaDir.chapterDirs += oldChapterDirs
            }
        }

        notifyChanges()
    }

    suspend fun removeSource(source: Source) {
        rootDownloadsDirMutex.withLock {
            rootDownloadsDir.sourceDirs -= source.id
        }

        notifyChanges()
    }

    fun invalidateCache() {
        lastRenew = 0L
        renewalJob?.cancel()
        renewCache(deleteDiskCache = true)
    }

    /**
     * Renews the downloads cache.
     */
    private fun renewCache(deleteDiskCache: Boolean = false) {
        // Avoid renewing cache if in the process nor too often
        // RK: the novel index renews by the same rule, at the interval the user set
        val renewHours = downloadPreferences.downloadIndexRenewHours.get()
        val isStale = DownloadIndexRules.isStale(lastRenew, System.currentTimeMillis(), renewHours)
        if (!isStale || renewalJob?.isActive == true) {
            return
        }

        var reached = true // RK: whether the storage answered this scan
        renewalJob = scope.launchIO {
            // The disk index is older than this scan and would replace it if read afterwards
            initJob.join()
            if (deleteDiskCache) diskCacheFile.delete()

            if (lastRenew == 0L) {
                _isInitializing.emit(true)
            }

            // Try to wait until extensions and sources have loaded
            var sources = emptyList<Source>()
            withTimeoutOrNull(30.seconds) {
                sources = getSources()
            }

            // A stored stub can share its name with an installed source, so a folder can belong to several ids
            val sourceIdsByDirName = sources.groupBy({ provider.getSourceDirName(it).lowercase() }, { it.id })

            rootDownloadsDirMutex.withLock {
                val updatedRootDir = RootDirectory(storageManager.getDownloadsDirectory(), tracksPartials = true) // RK

                // RK: a source or series folder a killed case-only rename left in flight is put back first
                val listed = updatedRootDir.dir?.listOrNull(context) // RK
                reached = listed != null // RK
                updatedRootDir.sourceDirs = recoverInFlightRenames(listed.orEmpty())
                    .filter { it.isDirectory && !it.name.isNullOrBlank() }
                    .flatMap { dir ->
                        val sourceDir = SourceDirectory(dir)
                        sourceIdsByDirName[dir.name!!.lowercase()].orEmpty().map { it to sourceDir }
                    }
                    .toMap()

                updatedRootDir.sourceDirs.values.distinct().map { sourceDir ->
                    async {
                        // RK: as the source folders above
                        sourceDir.mangaDirs = recoverInFlightRenames(sourceDir.dir?.listFiles().orEmpty().toList())
                            .filter { it.isDirectory && !it.name.isNullOrBlank() }
                            .associate { it.name!! to MangaDirectory(it) }

                        sourceDir.mangaDirs.values.forEach { mangaDir ->
                            val unfinished = mutableSetOf<String>() // RK
                            // RK: as the folders above, for a chapter whose title changed only in letter case
                            val chapterDirs = recoverInFlightRenames(mangaDir.dir?.listFiles().orEmpty().toList())
                                .mapNotNull {
                                    val name = it.name ?: return@mapNotNull null // RK
                                    when {
                                        // Ignore incomplete downloads
                                        !DownloadIndexRules.index(name, unfinished) -> null // RK
                                        // Folder of images
                                        it.isDirectory -> it.name
                                        // CBZ files
                                        it.isFile && it.extension == "cbz" -> it.nameWithoutExtension
                                        // Anything else is irrelevant
                                        else -> null
                                    }
                                }
                                .toSet()

                            mangaDir.chapterDirs = chapterDirs
                            if (unfinished.isNotEmpty()) mangaDir.unfinished = unfinished // RK
                        }
                    }
                }
                    .awaitAll()

                rootDownloadsDir = updatedRootDir
            }

            _isInitializing.emit(false)
        }.also {
            it.invokeOnCompletion(onCancelling = true) { exception ->
                if (exception != null && exception !is CancellationException) {
                    logcat(LogPriority.ERROR, exception) { "DownloadCache: failed to create cache" }
                }
                // A cancelled renewal (e.g. from invalidateCache) must not hold off the one replacing it
                // RK --> a scan the storage never answered is looked at again soon
                if (exception !is CancellationException) {
                    lastRenew = DownloadIndexRules.stamp(
                        System.currentTimeMillis(),
                        reached,
                    )
                }
                // RK <--
                // RK: stamp the tree that was just scanned, never at write time. The restore below
                // runs in its own coroutine, so a write racing it would persist the 0 this field
                // still holds and make the next launch re-scan for nothing.
                rootDownloadsDir.lastRenew = lastRenew
                notifyChanges()
            }
        }

        // Mainly to notify the indexing notifier UI
        notifyChanges()
    }

    private suspend fun getSources(): List<Source> {
        return sourceManager.getOnlineSources() + sourceManager.getStubSources()
    }

    private fun notifyChanges() {
        _changes.trySend(Unit)
        updateDiskCache()
    }

    private var updateDiskCacheJob: Job? = null
    private fun updateDiskCache() {
        updateDiskCacheJob?.cancel()
        updateDiskCacheJob = scope.launchIO {
            val change = unsaved.changed() // RK
            delay(1.seconds)
            val bytes = rootDownloadsDirMutex.withLock {
                protoBuf.encodeToByteArray(rootDownloadsDir)
            }
            ensureActive()
            try {
                diskCacheFile.writeBytes(bytes)
                unsaved.saved(change) // RK
            } catch (e: Throwable) {
                logcat(
                    priority = LogPriority.ERROR,
                    throwable = e,
                    message = { "Failed to write disk cache file" },
                )
            }
        }
    }
}

// RK -->
// Entries naming one folder become its first entry's instance; one naming no folder stays as it is. Null when two
// entries for one folder hold different contents, since only a rescan can tell which copy is current.
internal fun <K, V : Any> Map<K, V>.linkedByFolder(folderOf: (V) -> Any?, sameContents: (V, V) -> Boolean): Map<K, V>? {
    val first = HashMap<Any, V>()
    return mapValues { (_, value) ->
        val folder = folderOf(value) ?: return@mapValues value
        val kept = first.getOrPut(folder) { value }
        if (kept !== value && !sameContents(kept, value)) return null
        kept
    }
}

private fun SourceDirectory.sameAs(other: SourceDirectory) =
    mangaDirs.keys == other.mangaDirs.keys &&
        mangaDirs.all { (name, ours) ->
            val theirs = other.mangaDirs.getValue(name)
            ours.chapterDirs == theirs.chapterDirs && ours.unfinished == theirs.unfinished
        }
// RK <--

/**
 * Class to store the files under the root downloads directory.
 */
@Serializable
private class RootDirectory(
    @Contextual
    val dir: UniFile?,
    @Volatile
    var sourceDirs: Map<Long, SourceDirectory> = mapOf(),
    // RK: when this index was last checked against the filesystem.
    var lastRenew: Long = 0L,
    val tracksPartials: Boolean = false, // RK: older manual indexes need one scan to learn unfinished names
)

/**
 * Class to store the files under a source directory.
 */
@Serializable
private class SourceDirectory(
    @Contextual
    val dir: UniFile?,
    @Volatile
    var mangaDirs: Map<String, MangaDirectory> = mapOf(),
)

/**
 * Class to store the files under a manga directory.
 */
@Serializable
private class MangaDirectory(
    @Contextual
    val dir: UniFile?,
    // Replaced rather than changed in place, so the lock-free lookups always read a consistent set
    @Volatile
    var chapterDirs: Set<String> = emptySet(),
    // RK -->
    @Volatile
    var unfinished: Set<String> = emptySet(),
    // RK <--
)

private class UniFileAsStringSerializer(private val context: Context) : KSerializer<UniFile?> {
    override val descriptor: SerialDescriptor = PrimitiveSerialDescriptor("UniFile", PrimitiveKind.STRING)

    // Null fields are skipped by ProtoBuf before reaching this serializer
    override fun serialize(encoder: Encoder, value: UniFile?) {
        encoder.encodeString(value!!.uri.toString())
    }

    override fun deserialize(decoder: Decoder): UniFile? {
        return UniFile.fromUri(context, decoder.decodeString().toUri())
    }
}
