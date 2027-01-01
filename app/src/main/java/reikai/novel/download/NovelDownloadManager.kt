package reikai.novel.download

import android.content.Context
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.core.security.SecurityPreferences
import eu.kanade.tachiyomi.data.notification.Notifications
import eu.kanade.tachiyomi.util.system.activeNetworkState
import eu.kanade.tachiyomi.util.system.notificationManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import logcat.LogPriority
import mihon.core.metro.AppCoroutineScope
import reikai.data.notification.isHiddenAdult
import reikai.domain.download.ChapterFileGuard
import reikai.domain.download.ChapterSaved
import reikai.domain.download.DownloadPacing
import reikai.domain.download.DownloadProtection
import reikai.domain.download.DownloadRetry
import reikai.domain.download.MAX_PARALLEL_SOURCES
import reikai.domain.download.SeriesCompletions
import reikai.domain.download.SourceContacts
import reikai.domain.download.SourcePace
import reikai.domain.download.deletableDownloads
import reikai.domain.download.downloadNetworkIssue
import reikai.domain.download.downloadOwner
import reikai.domain.download.downloadRelease
import reikai.domain.download.hasRoomToDownload
import reikai.domain.download.movesDownloadFolder
import reikai.domain.download.parallelSourcesFor
import reikai.domain.download.readableDownloads
import reikai.domain.download.readerAccess
import reikai.domain.download.sharesDownloadFolder
import reikai.domain.download.withChapterFiles
import reikai.domain.entry.EntryId
import reikai.domain.entry.GetEntryCustomInfo
import reikai.domain.library.StoredType
import reikai.domain.manga.AdultContentChecker
import reikai.domain.novel.NovelChapterRepository
import reikai.domain.novel.NovelPreferences
import reikai.domain.novel.NovelRepository
import reikai.domain.novel.model.Novel
import reikai.domain.novel.model.NovelChapter
import reikai.domain.novel.model.withCustomInfo
import reikai.domain.novel.ownersOf
import reikai.domain.source.ReikaiSourcePreferences
import reikai.domain.source.SourceKey
import reikai.domain.source.SourceTitlesRepository
import reikai.novel.install.LnPluginInstaller
import reikai.novel.install.RunSources
import reikai.novel.install.describing
import reikai.novel.local.LocalNovelSource
import reikai.novel.source.EmptyChapterException
import reikai.novel.source.NovelSource
import reikai.novel.source.NovelSourceManager
import reikai.storage.deleteFile
import reikai.storage.listOrNull
import reikai.util.inOrderOf
import reikai.util.logFailure
import reikai.util.runCatchingCancellable
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.download.service.DownloadPreferences
import tachiyomi.i18n.MR
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

/**
 * App-scoped, text-only download engine for light-novel chapters. One queue, drained by [runQueue]'s lanes with
 * sources side by side up to the parallel limit, writes a self-contained HTML file per chapter under a stable-name
 * path ([NovelDownloadProvider]), and "downloaded" is decided from a disk scan
 * ([NovelDownloadCache]), so downloads survive reinstall, restore and storage moves. Draining runs inside
 * [NovelDownloadWorker], a foreground worker, so downloads survive backgrounding. Each chapter's source is resolved
 * from its `novelId`, so the entry points work from a cold background process.
 */
@Inject
@SingleIn(AppScope::class)
class NovelDownloadManager(
    @AppCoroutineScope private val scope: CoroutineScope,
    private val context: Context,
    private val provider: NovelDownloadProvider,
    private val cache: NovelDownloadCache,
    private val chapterRepo: NovelChapterRepository,
    private val novelRepo: NovelRepository,
    private val sourceManager: NovelSourceManager,
    private val installer: LnPluginInstaller,
    private val downloadPreferences: DownloadPreferences,
    private val sourcePreferences: ReikaiSourcePreferences,
    private val novelPreferences: NovelPreferences,
    private val saver: NovelChapterSaver,
    private val securityPreferences: SecurityPreferences,
    private val adultChecker: AdultContentChecker,
    private val sourceTitles: SourceTitlesRepository,
    private val getEntryCustomInfo: GetEntryCustomInfo,
    private val sourceContacts: SourceContacts,
    private val chapterSaved: ChapterSaved,
    private val fileGuard: ChapterFileGuard,
) {

    private val store = NovelDownloadStore(context, chapterRepo)

    /**
     * Held for every write to [store]. Each write follows the live queue's change, and a rewrite reads the
     * live queue under it, so no write can put back a row the queue already dropped.
     */
    private val storeLock = Any()

    private val _queueState = MutableStateFlow<List<NovelDownload>>(emptyList())
    val queueState: StateFlow<List<NovelDownload>> = _queueState.asStateFlow()

    /** Each source a lane holds and the novel it is on, held across the between-chapter pacing delay. */
    private val lanes = MutableStateFlow<Map<String, Long>>(emptyMap())

    /** The novels being downloaded, held across the pacing delay so a card doesn't flicker to "Queued". */
    val downloadingNovelIds: Flow<Set<Long>> = lanes.map { it.values.toSet() }.distinctUntilChanged()

    /** True while the drain worker is running (drives the queue FAB's Pause/Resume); false when the
     *  user paused or the queue is idle. Mirrors the manga DownloadManager.isDownloaderRunning, pinned by
     *  DownloadQueueProvider.isRunning, which both queue adapters answer from their worker. */
    val isDownloaderRunning: Flow<Boolean> get() = NovelDownloadWorker.isRunningFlow(context)

    /** Chapters finished per novel while it stayed queued, read by the download queue's cards. */
    val completions = SeriesCompletions()

    /**
     * Held for a whole [runQueue], so one drain runs at a time. A second call waits rather than
     * returning: a paused drain can still be unwinding a blocking save when Resume starts the next
     * worker, and a caller that returned then would end that worker with the queue left idle.
     */
    private val drainLock = Mutex()

    /**
     * Held across a chapter's write, which first checks the row is still queued and reads its names afresh,
     * and across each change that moves or deletes files. A chapter dropped or renamed while its fetch ran is
     * then never written under a folder or name that has gone, which Mihon gets by cancelling the removed
     * download's job. Never held across a fetch, or one slow site would stop every source's writes.
     */
    private val saveLock = Mutex()

    /** Held while a lane picks its next chapter, so two lanes can never take one source. */
    private val claimLock = Mutex()

    // Set under [claimLock] when a drain's last lane finds nothing left, so a chapter queued after it starts another
    // worker rather than one KEEP drops while the finished worker is still winding down.
    private var drainEnded = true

    /** Held through a wait for the network, so one lane reports it and the others queue behind that one. */
    private val networkWait = Mutex()

    /** Which source each queued novel reads from, filled as [claimNext] meets them. Under [claimLock]. */
    private val novelSources = HashMap<Long, String>()

    // A new set per run, so each run loads a failed plugin again once.
    @Volatile
    private var runSources = RunSources(installer, sourceManager)

    /**
     * Loads the saved queue on launch, off the main thread, behind anything queued meanwhile, as Mihon's
     * Downloader appends its restored queue. A row no longer saved by the time it lands (cancelled or
     * cleared while the restore read the database) stays out. Nothing starts here, as in Mihon: a worker
     * the system was running is rescheduled by WorkManager, and any other queue waits for Resume. It is
     * also why the manager's consumers take a provider: building it reads the database.
     */
    private val restoreJob = scope.launch {
        val restored = store.restore()
        synchronized(storeLock) {
            val saved = store.persisted().mapTo(HashSet()) { it.chapterId }
            _queueState.update { current ->
                val live = current.mapTo(HashSet()) { it.chapterId }
                current + restored.filter { it.chapterId in saved && it.chapterId !in live }
            }
        }
    }

    /** True once the launch restore is in [queueState], which it updates before it completes. */
    val isQueueRestored: Boolean get() = restoreJob.isCompleted

    suspend fun awaitQueueRestored() = restoreJob.join()

    /** How many chapters of [novel] are on disk, from the same cache the reader consults. */
    fun getDownloadCount(novel: Novel): Int = cache.getDownloadCount(novel)

    /** The downloaded HTML for a chapter, or null when it isn't downloaded. No host involvement. */
    // An emptied file fails to read, rather than reading or exporting blank
    suspend fun getChapterText(given: Novel, chapter: NovelChapter, fromSource: Boolean = false): String? {
        // The reader keeps the row it opened with, whose title a refresh may have changed since.
        val novel = given.copy(title = fileGuard.currentTitle(StoredType.NOVELS, given.downloadOwner()))
        return withChapterFiles(StoredType.NOVELS, fileGuard.titleFolder(novel.title)) {
            val (current, access) = fileGuard.readerAccess(
                StoredType.NOVELS,
                novel.downloadOwner(),
                chapter,
                NovelChapter::downloadRelease,
                chapterRepo::getById,
            ) ?: throw IOException(context.stringResource(MR.strings.chapter_not_found))
            if (fromSource) return@withChapterFiles null
            readText(novel, current, access)
        }
    }

    private fun readText(novel: Novel, chapter: NovelChapter, access: DownloadProtection): String? {
        if (!access.readable(chapter.id)) return null
        val copy = access.copies[chapter.id]
        val text = if (copy != null) provider.readChapter(copy) else provider.readChapter(novel, chapter)
        return text?.ifBlank { throw EmptyChapterException(MR.strings.novel_download_empty) }
    }

    // Inspect the book once, but hold the lock for only one file at a time. No HTML is buffered between reads.
    internal fun bookReader(novel: Novel, chapters: List<NovelChapter>): suspend (NovelChapter) -> String? {
        val releases = chapters.associateBy({ it.id }, { it.downloadRelease() })
        var version = -1L
        var access = DownloadProtection(emptySet(), emptySet())
        return { chapter ->
            val release = chapter.downloadRelease()
            check(release == releases[chapter.id])
            withChapterFiles(StoredType.NOVELS, fileGuard.titleFolder(novel.title)) {
                val current = fileGuard.novelVersion()
                if (version != current) {
                    access = fileGuard.inspect(StoredType.NOVELS, novel.downloadOwner(), releases.values.toList())
                    version = current
                }
                val checked = if (chapter.id in access.needsListing) inspect(novel, chapter) else access
                readText(novel, chapter, checked)
            }
        }
    }

    private suspend fun inspect(novel: Novel, chapter: NovelChapter) =
        fileGuard.inspect(
            StoredType.NOVELS,
            novel.downloadOwner(),
            listOf(chapter.downloadRelease()),
        )

    /** [novel] and [chapter] as stored now, or null once they can no longer take the download begun for them. */
    private suspend fun writableRows(novel: Novel, chapter: NovelChapter): Pair<Novel, NovelChapter>? {
        val owner = novelRepo.getById(novel.id)?.takeIf { it.source == novel.source } ?: return null
        val current = chapterRepo.getById(chapter.id)?.takeIf { it.url == chapter.url } ?: return null
        return (owner to current).takeUnless { blocked(owner, current) }
    }

    private suspend fun blocked(novel: Novel, chapter: NovelChapter) = !inspect(novel, chapter).writable(chapter.id)

    /** Queue [chapters], dropping any already on disk, as Mihon's Downloader.queueChapters does, so no
     *  caller can fetch a downloaded chapter again. Suspends to look up each chapter's own novel. */
    suspend fun downloadChapters(chapters: List<NovelChapter>) {
        val owners = novelRepo.ownersOf(chapters)
        val onDisk = chapters.groupBy { it.novelId }.flatMapTo(hashSetOf()) { (id, rows) ->
            val novel = owners[id] ?: return@flatMapTo emptySet()
            if (LocalNovelSource.isLocal(novel.source)) {
                rows.map { it.id }
            } else {
                val found = cache.indexedChapterIds(novel, rows)
                val hits = rows.filter { it.id in found }.map { it.downloadRelease() }
                fileGuard.readableDownloads(StoredType.NOVELS, novel.downloadOwner(), hits)
            }
        }
        val targets = chapters
            .filterNot { it.id in onDisk }
            .map { ch -> NovelDownload(novelId = ch.novelId, chapterId = ch.id, url = ch.url) }
        if (targets.isEmpty()) return
        // Only what was not queued is saved, as Mihon's Downloader stores only its toAdd: saving a queued row
        // again gives it a new order, so a restart would move it last. A failed row is handed back too, for the
        // one a missing source took out of the saved queue; the store keeps a row still saved as it is.
        var added = emptyList<NovelDownload>()
        // Both under the lock, so a dequeue between them cannot leave a row saved that the queue dropped.
        synchronized(storeLock) {
            _queueState.update { current ->
                val byId = current.associateByTo(LinkedHashMap()) { it.chapterId }
                // Re-queue an errored entry, add a brand-new one, leave a queued/active one alone.
                added = targets.filter { t ->
                    byId[t.chapterId].let { it == null || it.state == NovelDownload.State.ERROR }
                }
                added.forEach { byId[it.chapterId] = it }
                byId.values.toList()
            }
            store.addAll(added)
        }
        // Adding downloads implies wanting them, so clear any user pause and (re)start the drain.
        sourcePreferences.novelDownloadsPaused.set(false)
        dismissPausedNotification()
        NovelDownloadWorker.start(context, replace = claimLock.withLock { drainEnded })
    }

    /** Stop the running job and clear the entire pending queue. Downloaded chapters are kept; only
     *  what's still queued is discarded. */
    fun cancelAllDownloads() {
        NovelDownloadWorker.stop(context)
        sourcePreferences.novelDownloadsPaused.set(false)
        synchronized(storeLock) {
            _queueState.value = emptyList()
            store.clear()
        }
        completions.clear()
        dismissPausedNotification()
    }

    private fun dismissPausedNotification() {
        context.notificationManager.cancel(Notifications.ID_NOVEL_DOWNLOADER_PAUSED)
    }

    /** User pause: stop the drain without clearing the queue. The flag only tells the worker's last
     *  notification to offer Resume, since nothing restarts a queue on launch anyway. The worker is
     *  cancelled; an in-flight chapter goes back to QUEUE at the next drain start (see [runQueue]). */
    fun pauseDownloads() {
        sourcePreferences.novelDownloadsPaused.set(true)
        NovelDownloadWorker.stop(context)
    }

    val isPausedByUser: Boolean get() = sourcePreferences.novelDownloadsPaused.get()

    /** User resume: clear the pause and restart the drain. */
    fun startDownloads() {
        sourcePreferences.novelDownloadsPaused.set(false)
        dismissPausedNotification()
        NovelDownloadWorker.start(context)
    }

    /** Drop chapters from the pending queue without deleting any downloaded file/flag (the chip's
     *  CANCEL action). Sibling of [deleteChapters], which also removes the on-disk file. */
    fun cancelDownloads(chapterIds: List<Long>) {
        val ids = chapterIds.toSet()
        if (ids.isEmpty()) return
        dequeue(ids)
    }

    /** Bump a queued chapter to the front so it downloads next, retrying it if it failed, and persist
     *  the order, as manga's startDownloadNow does. No-op if it isn't queued. */
    fun startDownloadNow(chapterId: Long) {
        _queueState.update { q ->
            val target = q.find { it.chapterId == chapterId } ?: return@update q
            val front = if (target.state ==
                NovelDownload.State.ERROR
            ) {
                target.copy(state = NovelDownload.State.QUEUE)
            } else {
                target
            }
            listOf(front) + q.filter { it.chapterId != chapterId }
        }
        persistQueue()
        startDownloads()
    }

    /**
     * Puts the pending queue in [downloads]' order (drag-to-reorder or sort from the queue screen) and
     * persists it, so a cold restart drains in the new order. [downloads] may be an older copy, so only
     * its order is taken: a chapter that left the queue since stays out and one queued since is kept,
     * last. The drain re-reads the queue each step, so the in-flight chapter is left alone. A failed chapter is
     * queued again, as manga's reorder (upstream's updateQueue) queues every chapter it orders.
     */
    fun reorderQueue(downloads: List<NovelDownload>) {
        _queueState.update { q ->
            q.inOrderOf(downloads.map { it.chapterId }) { it.chapterId }.map { it.queuedIfFailed() }
        }
        persistQueue()
    }

    private fun NovelDownload.queuedIfFailed(): NovelDownload =
        if (state == NovelDownload.State.ERROR) copy(state = NovelDownload.State.QUEUE, failure = null) else this

    /**
     * Rewrites the saved queue from the live one as it is at write time, once the launch restore has
     * landed: a rewrite before it would delete the saved rows it has not read yet. A failed row the saved
     * queue no longer holds stays out, since its failure took it out on purpose (a missing source).
     */
    private fun persistQueue() {
        scope.launch {
            restoreJob.join()
            synchronized(storeLock) {
                val saved = store.persisted().mapTo(HashSet()) { it.chapterId }
                store.replaceAll(
                    _queueState.value.filter { it.state != NovelDownload.State.ERROR || it.chapterId in saved },
                )
            }
        }
    }

    /** Call after the live queue dropped [chapterIds], or failed them for good, so a rewrite cannot save them again. */
    private fun removeSaved(chapterIds: Collection<Long>) {
        synchronized(storeLock) { store.removeAll(chapterIds) }
    }

    /** Relocate a downloaded chapter's file after a source re-title, keeping the disk index in sync.
     *  Called from the chapter sync; no-op when the chapter isn't downloaded. */
    suspend fun renameChapter(novel: Novel, oldChapter: NovelChapter, newChapter: NovelChapter) = saveLock.withLock {
        withChapterFiles(StoredType.NOVELS, fileGuard.titleFolder(novel.title)) {
            // Sync has already updated the row. Check the old name too before moving a file out of it.
            if (oldChapter.url != newChapter.url) return@withChapterFiles
            val old = inspect(novel, oldChapter)
            val next = inspect(novel, newChapter)
            if (oldChapter.id != newChapter.id || !next.writable(newChapter.id) || oldChapter.id in old.occupied) {
                return@withChapterFiles
            }
            if (oldChapter.id in old.needsListing || newChapter.id in next.needsListing) {
                val moved = withIOContext {
                    next.renameShared(
                        context,
                        newChapter.id,
                        old,
                        provider.findChapterFile(novel, oldChapter),
                        provider.chapterFileName(newChapter),
                    )
                }
                if (moved) cache.invalidate()
                return@withChapterFiles
            }
            val renamed = withIOContext { provider.renameChapter(novel, oldChapter, newChapter) }
            if (renamed) cache.renameChapter(novel, oldChapter, newChapter)
        }
    }

    /**
     * Stores [newTitle] through [commit], then moves the novel's downloads to its folder, the twin of
     * `DownloadManager.renameManga`, pinned by [movesDownloadFolder]. Both happen under the save lock: a chapter
     * saved between them takes the new title and makes its folder first, stranding the old one. As there, the
     * novel's queued chapters are dropped first, so none is written into the folder being moved. Answers what
     * [commit] did. Null defers only the title while a protected release depends on this folder.
     */
    suspend fun renameNovel(novel: Novel, newTitle: String, commit: suspend () -> Boolean): Boolean? =
        saveLock.withLock {
            withChapterFiles(StoredType.NOVELS) {
                val owner = novel.downloadOwner()
                if (fileGuard.blocksTitleMove(StoredType.NOVELS, owner, newTitle)) {
                    return@withChapterFiles null
                }
                withContext(NonCancellable) {
                    if (!commit()) return@withContext false
                    moveNovelFolder(novel, newTitle)
                    true
                }
            }
        }

    // Under the save lock, which the folder is looked up under too: the chapter being saved may be creating it.
    private suspend fun moveNovelFolder(novel: Novel, newTitle: String) {
        val dir = provider.findNovelDir(novel) ?: return
        val newName = provider.novelDirName(newTitle)
        if (dir.name == newName) return
        val otherFolders = otherFolderNames(novel)
        if (!movesDownloadFolder(dir, newName, otherFolders)) return
        cancelDownloads(_queueState.value.filter { it.novelId == novel.id }.map { it.chapterId })
        if (withIOContext { provider.renameNovel(novel, newTitle) }) {
            cache.renameNovel(novel, newTitle)
        } else {
            logcat(LogPriority.ERROR) { "Failed to rename the download folder of novel ${novel.id}" }
        }
    }

    /**
     * The Delete a user asked for: [chapters]' downloads go, but for what [deletableDownloads] keeps, as
     * manga's `DownloadManager.deleteChapters` does. Automatic removal filters through
     * NovelRemovableDownloads before it calls this, which is where the kept categories are asked.
     */
    fun deleteChapters(chapters: List<NovelChapter>) {
        if (chapters.isEmpty()) return
        scope.launch {
            val deletable = deletableDownloads(
                chapters,
                allowBookmarked = novelPreferences.removeBookmarkedChapters().get(),
                isBookmarked = NovelChapter::bookmark,
            )
            if (deletable.isEmpty()) return@launch
            saveLock.withLock {
                dequeue(deletable.mapTo(HashSet()) { it.id })
                deleteChapterFiles(deletable)
            }
        }
    }

    /** The novel's download directory, for the details overflow's Open folder; null until something
     *  is downloaded. The novel side of the lookup [reikai.presentation.details.openDownloadFolder] opens
     *  for both types, which owns the nothing-downloaded case. */
    suspend fun findNovelDir(novel: Novel) = withIOContext { provider.findNovelDir(novel) }

    /**
     * Drop the whole novel: everything it has queued, then its folder, or only its chapters from a shared one.
     * Twin of manga's DownloadManager.deleteManga, pinned by EmptiedPausedQueueConformanceTest.
     *
     * Chapter-by-chapter deletion cannot do this job. It only reaches what the disk cache already
     * reports, and a queued chapter is not downloaded yet, so the worker would keep fetching into a
     * novel migrated away from.
     */
    suspend fun awaitDeleteNovel(novel: Novel): Unit = saveLock.withLock {
        withIOContext {
            // Saved rows the launch restore has not landed yet go too, or it would bring them back.
            val ids = _queueState.value.filter { it.novelId == novel.id }.mapTo(HashSet()) { it.chapterId }
            synchronized(storeLock) { store.persisted() }.filter { it.entryId == novel.id }.mapTo(ids) { it.chapterId }
            dequeue(ids)
            withChapterFiles(StoredType.NOVELS, fileGuard.titleFolder(novel.title)) {
                // Asked and deleted as one folder: a second lookup could find what the first one missed, unchecked
                val folder = provider.findNovelDir(novel)
                val isShared = folderIsShared(novel, folder?.name)
                if (isShared || fileGuard.protectedFolder(StoredType.NOVELS, novel.downloadOwner())) {
                    deleteChapterFiles(novel, chapterRepo.getByNovelId(novel.id))
                    if (!isShared) {
                        val left = folder?.listOrNull(context).orEmpty()
                        val spare = fileGuard.unclaimed(StoredType.NOVELS, novel.downloadOwner(), left)
                        spare.forEach { val _ = it.deleteFile() }
                        if (spare.isNotEmpty()) cache.invalidate()
                        if (provider.deleteNovelIfEmpty(novel)) cache.removeNovel(novel)
                    }
                } else {
                    provider.deleteNovel(novel, folder)
                    cache.removeNovel(novel)
                }
            }
        }
    }

    // As DownloadManager.deleteManga asks: a folder another novel is named onto holds its downloads.
    private suspend fun folderIsShared(novel: Novel, folder: String?): Boolean =
        folder != null && sharesDownloadFolder(folder, otherFolderNames(novel))

    // Every other novel named into the novel's source folder, which holds that one source alone
    private suspend fun otherFolderNames(novel: Novel): List<String> =
        sourceTitles.otherNovelTitles(setOf(novel.source), novel.id).map(provider::novelDirName)

    /**
     * Drops [ids] from the live queue and the saved one in one step under [storeLock], which the launch
     * restore's merge also holds, so it can never land between the two and put a removed row back.
     */
    private fun dequeue(ids: Set<Long>) {
        synchronized(storeLock) {
            _queueState.update { q -> q.filter { it.chapterId !in ids } }
            store.removeAll(ids)
        }
        afterDequeue()
    }

    /** After the user removed chapters: a paused queue emptied one series at a time has nothing left to resume. */
    private fun afterDequeue() {
        retainQueuedCompletions()
        if (_queueState.value.isEmpty()) dismissPausedNotification()
    }

    private fun retainQueuedCompletions() {
        completions.retainOnly(_queueState.value.mapTo(HashSet()) { it.novelId })
    }

    private suspend fun deleteChapterFiles(chapters: List<NovelChapter>) {
        val novelsById = novelRepo.ownersOf(chapters)
        chapters.groupBy { it.novelId }.forEach { (novelId, owned) ->
            val novel = novelsById[novelId] ?: return@forEach
            withChapterFiles(StoredType.NOVELS, fileGuard.titleFolder(novel.title)) {
                deleteChapterFiles(novel, owned)
            }
        }
    }

    private suspend fun deleteChapterFiles(novel: Novel, chapters: List<NovelChapter>) {
        val access = fileGuard.inspect(StoredType.NOVELS, novel.downloadOwner(), chapters.map { it.downloadRelease() })
        val selected = chapters.filter { access.readable(it.id) }.mapNotNull { access.copies[it.id] }
        selected.forEach { val _ = it.deleteFile() }
        if (selected.isNotEmpty()) cache.invalidate()
        val safe = chapters.filterNot { access.blocked(it.id) || it.id in access.needsListing }
        if (safe.isEmpty()) return
        provider.deleteChapters(novel, safe)
        cache.removeChapters(novel, safe)
        // A novel left with nothing downloaded loses its folder, as a manga does.
        if (provider.deleteNovelIfEmpty(novel)) cache.removeNovel(novel)
    }

    /**
     * Drain the queue until empty, up to the parallel source limit of sources at once, each one chapter at a time
     * and paced, so a slow site holds up only itself. Called by [NovelDownloadWorker]; the worker stays foreground
     * for the duration. Waits for the launch restore first, so a worker WorkManager reschedules after a restart
     * sees the saved queue. [onProgress] reports the chapter being downloaded, or why the drain is paused.
     */
    suspend fun runQueue(
        onProgress: suspend (NovelDownloadProgress) -> Unit,
        onError: (novel: Novel?, chapterName: String?, error: String?, isAdult: Boolean) -> Unit,
    ) = drainLock.withLock {
        // Off WorkManager's default dispatcher, since an image fetch and a file write block.
        withIOContext {
            try {
                claimLock.withLock { drainEnded = false }
                installer.ensureLoaded()
                restoreJob.join()
                // Everything still in the queue goes back to QUEUE, matching manga's Downloader.start. A
                // finished download leaves the queue, so what is left is either DOWNLOADING from a drain
                // that was cancelled (a user pause, a crash, a force-kill) or ERROR, which is exactly what
                // Resume is for. The loop below only picks QUEUE, so an ERROR row left as it is would never run.
                _queueState.update { q -> q.map { it.copy(state = NovelDownload.State.QUEUE) } }
                val done = AtomicInteger(0)
                val reporting = Mutex()
                val report: suspend (NovelDownloadProgress) -> Unit = { reporting.withLock { onProgress(it) } }
                val pace = SourcePace()
                coroutineScope {
                    repeat(MAX_PARALLEL_SOURCES) {
                        launch {
                            while (true) {
                                val next = claimNext(report) ?: break
                                try {
                                    download(next, done, pace, report, onError)
                                } finally {
                                    lanes.update { it - next.source }
                                }
                            }
                        }
                    }
                }
            } finally {
                novelSources.clear()
                runSources = RunSources(installer, sourceManager)
            }
        }
    }

    private class Claimed(val download: NovelDownload, val source: String)

    /**
     * The first queued chapter whose source no lane holds, with that source taken, or null once the queue has
     * nothing queued and no lane running. A lane with nothing it may take waits, so a chapter queued mid-drain or
     * a limit raised mid-drain reaches a free lane. No network, or Wi-Fi only off Wi-Fi, pauses the drain instead
     * of failing chapters, with the worker kept foreground as manga's is.
     */
    private suspend fun claimNext(report: suspend (NovelDownloadProgress) -> Unit): Claimed? {
        while (true) {
            if (hasQueued() && networkIssue() != null) {
                networkWait.withLock { awaitNetwork(report) }
                continue
            }
            val limit = downloadPreferences.parallelSourceLimit
            val seen = Triple(_queueState.value, lanes.value, limit.get())
            val claimed = claimLock.withLock {
                if (lanes.value.isEmpty() && !hasQueued()) {
                    drainEnded = true
                    return null
                }
                if (lanes.value.size >= parallelSourcesFor(seen.third)) return@withLock null

                val next = _queueState.value
                    .asSequence()
                    .filter { it.state == NovelDownload.State.QUEUE }
                    .firstOrNull { sourceOf(it.novelId) !in lanes.value }
                    ?: return@withLock null
                val source = sourceOf(next.novelId)
                lanes.update { it + (source to next.novelId) }
                Claimed(next, source)
            }
            if (claimed != null) return claimed
            combine(_queueState, lanes, limit.changes().onStart { emit(limit.get()) }, ::Triple).first { it != seen }
        }
    }

    // A novel gone from the database still needs a lane: its row fails there, and "" is no real source.
    private suspend fun sourceOf(novelId: Long): String =
        novelSources.getOrPut(novelId) { novelRepo.getById(novelId)?.source.orEmpty() }

    private suspend fun download(
        claimed: Claimed,
        done: AtomicInteger,
        pace: SourcePace,
        onProgress: suspend (NovelDownloadProgress) -> Unit,
        onError: (novel: Novel?, chapterName: String?, error: String?, isAdult: Boolean) -> Unit,
    ) {
        val next = claimed.download
        val novel = novelRepo.getById(next.novelId)
        val source = novel?.let { runSources.get(it.source) }
        // The least delay the source declares binds its retries as well as its pacing.
        val minimumMs = source?.minimumRequestDelayMs ?: 0L
        // A source an update or an earlier run reached moments ago waits out its delay before this chapter too.
        delay(sourceContacts.waitBefore(SourceKey.Novel(claimed.source), paceFloor(claimed.source, minimumMs)))
        if (!startDownloading(next.chapterId)) return
        // What the notices name it by; the chapter is still saved under the source title.
        val shown = novel?.withCustomInfo(getEntryCustomInfo.await(EntryId.Novel(novel.id)))
        val chapter = chapterRepo.getById(next.chapterId)
        val total = pendingTotal(done.get())
        val isAdult = isHiddenAdult(
            novel,
            securityPreferences.hideAdultNotificationContent.get(),
            Novel::id,
            adultChecker::adultNovelIdsAmong,
        )
        // A row whose novel or chapter is gone can never download, so it fails at once rather than after the retries.
        if (novel == null || chapter == null || chapter.novelId != next.novelId ||
            (
                chapter.url != next.url && !fileGuard.verifiedMove(
                    StoredType.NOVELS,
                    novel.downloadOwner(),
                    chapter.id,
                    next.url,
                    chapter.url,
                )
                ) || blocked(novel, chapter)
        ) {
            val reason = context.stringResource(
                if (novel == null) MR.strings.details_not_found else MR.strings.chapter_not_found,
            )
            setState(next.chapterId, NovelDownload.State.ERROR, reason)
            removeSaved(listOf(next.chapterId))
            onError(shown, chapter?.name, reason, isAdult)
            return
        }
        // No retry or Resume can fetch from a source that is gone, so the row fails at once and leaves the
        // saved queue, as Mihon's DownloadStore.restore drops a manga row whose source is missing. An
        // installed plugin that failed to load again keeps its row, since the next run retries it.
        if (source == null) {
            val loadFailure = installer.failures.value.describing(novel.source, context)
            val reason = loadFailure
                ?: context.stringResource(MR.strings.source_not_installed, sourceManager.nameOf(novel.source))
            setState(next.chapterId, NovelDownload.State.ERROR, reason)
            if (loadFailure == null) removeSaved(listOf(next.chapterId))
            onError(shown, chapter.name, reason, isAdult)
            return
        }
        // Checked before the fetch, so a full disk costs no source request and no retries.
        if (!hasRoomToDownload(provider.availableSpace())) {
            val reason = context.stringResource(MR.strings.download_insufficient_space)
            setState(next.chapterId, NovelDownload.State.ERROR, reason)
            onError(shown, chapter.name, reason, isAdult)
            return
        }
        onProgress(NovelDownloadProgress.Downloading(done.get(), total, shown?.title.orEmpty(), isAdult, shown))
        // Try a few times before giving up so a transient network blip or a momentarily
        // rate-limited source doesn't kill the chapter on the first stumble. The manga Downloader
        // retries each page image on this schedule; a chapter's text is one fetch, so the unit
        // here is the chapter. Backoff is separate from the cross-chapter pacing below.
        var ok = false
        var attempt = 0
        var lastError: Throwable? = null
        var connectionLost = false
        var dropped = false
        var stale = false
        try {
            while (true) {
                // A pause cancels the worker mid-attempt, and the last attempt has no delay to rethrow it.
                ok = runCatchingCancellable {
                    if (attempt > 0 && writableRows(novel, chapter) == null) {
                        stale = true
                        return@runCatchingCancellable false
                    }
                    val html = source.parseChapter(chapter.url).ifBlank { throw EmptyChapterException() }
                    val selfContained = saver.prepare(source, html, chapter.url)
                    saveLock.withLock {
                        // Cancelled, or its novel deleted or renamed, while the fetch ran: nothing to write
                        dropped = _queueState.value.none { it.chapterId == next.chapterId }
                        if (dropped) return@withLock true
                        // A sync can change the destination name during the fetch. Never write the old
                        // response to a release that disappeared or changed address in the meantime.
                        val (owner, current) = writableRows(novel, chapter) ?: run {
                            stale = true
                            return@withLock false
                        }
                        saver.write(owner, current, selfContained) != NovelChapterSaver.SaveResult.FAILED
                    }
                }.getOrElse {
                    lastError = it
                    logFailure(it) {
                        "Novel chapter download attempt ${attempt + 1} failed: chapter=${next.chapterId}"
                    }
                    false
                }
                if (ok || stale) break
                // A drop mid-download is a pause, not a failure: stop retrying and let claimNext's
                // network check wait it out, instead of spending retries (off Wi-Fi too) and erroring it.
                if (networkIssue() != null) {
                    connectionLost = true
                    break
                }
                // An empty answer is the source's, not a blip, so trying again gets the same.
                if (attempt >= DownloadRetry.MAX_RETRIES || lastError is EmptyChapterException) break
                delay(maxOf(DownloadRetry.delayBefore(attempt).inWholeMilliseconds, minimumMs))
                attempt++
            }
        } finally {
            // Also when a pause cancels a fetch, which may have reached the site.
            sourceContacts.record(SourceKey.Novel(claimed.source))
        }
        if (connectionLost) {
            // Requeue so it's re-picked when the connection returns (not left DOWNLOADING or ERROR).
            setState(next.chapterId, NovelDownload.State.QUEUE)
            return
        }
        // A dropped row is already out of the queue and the store, and neither finished nor failed.
        if (ok && !dropped) {
            completions.record(next.novelId)
            // Never fails the download it follows: the chapter is saved, and only its translation is lost
            runCatchingCancellable {
                chapterSaved.saved(EntryId.Novel(next.novelId), next.chapterId, chapter.sourceOrder)
            }
                .onFailure { logcat(LogPriority.WARN, it) { "Queueing a downloaded chapter's translation failed" } }
            // Together, or the launch restore could land between them and bring the finished row back.
            synchronized(storeLock) {
                _queueState.update { q -> q.filter { it.chapterId != next.chapterId } }
                store.removeAll(listOf(next.chapterId))
            }
            retainQueuedCompletions()
            done.incrementAndGet()
        } else if (!ok) {
            // Stays in the saved queue, as a failed manga chapter does: only a finished download
            // leaves it, so after a restart the row is back as Queued and waits for Resume.
            val reason = if (stale) {
                removeSaved(listOf(next.chapterId))
                context.stringResource(MR.strings.chapter_not_found)
            } else if (lastError is EmptyChapterException) {
                context.stringResource(MR.strings.novel_chapter_empty)
            } else {
                lastError?.message
            }
            setState(next.chapterId, NovelDownload.State.ERROR, reason)
            onError(shown, chapter.name, reason, isAdult)
        }
        // Per-source pacing, by the user's delay and DownloadPacing's back-off, so a
        // rate-limited or blocked site slows down on its own without dragging healthy sources.
        val floorMs = paceFloor(claimed.source, minimumMs)
        // Only with more of this source to come, so a finished source frees its slot for one still waiting.
        delay(pace.waitAfter(claimed.source, ok, floorMs, hasQueuedFrom(claimed.source), Random.nextDouble()))
    }

    private fun paceFloor(source: String, minimumMs: Long) = DownloadPacing.floorFor(
        source,
        novelPreferences.downloadChapterDelayMs().get(),
        DownloadPacing.parse(novelPreferences.downloadSourceDelays().get()),
        minimumMs = minimumMs,
    )

    /** Marks a claimed chapter as downloading, or false when it left the queue while its source waited. */
    private fun startDownloading(chapterId: Long): Boolean {
        var started = false
        _queueState.update { q ->
            started = false
            q.map {
                if (it.chapterId == chapterId && it.state == NovelDownload.State.QUEUE) {
                    started = true
                    it.copy(state = NovelDownload.State.DOWNLOADING)
                } else {
                    it
                }
            }
        }
        return started
    }

    private fun networkIssue() =
        downloadNetworkIssue(context.activeNetworkState(), downloadPreferences.downloadOnlyOverWifi.get())

    /** Why the drain waits for a network right now, or null when it may fetch. */
    fun networkPause(): NovelDownloadProgress.Paused? =
        networkIssue()?.let { NovelDownloadProgress.Paused(context.stringResource(it)) }

    // Ends once nothing is left to fetch too, so an emptied paused queue ends the drain.
    private suspend fun awaitNetwork(onProgress: suspend (NovelDownloadProgress) -> Unit) {
        while (hasQueued()) {
            onProgress(networkPause() ?: return)
            delay(NETWORK_RECHECK_MS)
        }
    }

    private fun hasQueued() = _queueState.value.any { it.state == NovelDownload.State.QUEUE }

    private suspend fun hasQueuedFrom(source: String) = claimLock.withLock {
        _queueState.value.any { it.state == NovelDownload.State.QUEUE && sourceOf(it.novelId) == source }
    }

    // Failed chapters stay queued but are not counted: only Resume runs them again.
    private fun pendingTotal(done: Int) = done + _queueState.value.count { it.state != NovelDownload.State.ERROR }

    private fun setState(chapterId: Long, state: NovelDownload.State, failure: String? = null) {
        _queueState.update { q ->
            q.map { if (it.chapterId == chapterId) it.copy(state = state, failure = failure) else it }
        }
    }

    companion object {
        /** How often a drain paused for the network checks it again. */
        private const val NETWORK_RECHECK_MS = 5_000L
    }
}
