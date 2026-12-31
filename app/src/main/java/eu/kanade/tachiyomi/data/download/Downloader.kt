package eu.kanade.tachiyomi.data.download

import android.content.Context
import com.hippo.unifile.UniFile
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.domain.chapter.model.toSChapter
import eu.kanade.domain.manga.model.getComicInfo
import eu.kanade.tachiyomi.data.download.model.Download
import eu.kanade.tachiyomi.data.library.LibraryUpdateNotifier
import eu.kanade.tachiyomi.data.notification.NotificationHandler
import eu.kanade.tachiyomi.network.HttpException
import eu.kanade.tachiyomi.source.UnmeteredSource
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.online.HttpSource
import eu.kanade.tachiyomi.util.storage.DiskUtil
import eu.kanade.tachiyomi.util.storage.DiskUtil.NOMEDIA_FILE
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import logcat.LogPriority
import mihon.core.archive.ZipWriter
import mihon.core.metro.AppCoroutineScope
import mihon.data.cache.ChapterCache
import nl.adaptivity.xmlutil.serialization.XML
import okhttp3.Response
import okio.buffer
import okio.source
import reikai.data.download.FinishedChapterFolder
import reikai.data.download.ResumedImageDownload
import reikai.domain.download.ChapterFileGuard // RK
import reikai.domain.download.ChapterSaved
import reikai.domain.download.DownloadPacing
import reikai.domain.download.DownloadRetry
import reikai.domain.download.SeriesCompletions
import reikai.domain.download.SourceContacts
import reikai.domain.download.SourcePace
import reikai.domain.download.downloadOwner // RK
import reikai.domain.download.downloadRelease
import reikai.domain.download.hasRoomToDownload // RK
import reikai.domain.download.parallelPagesFor // RK
import reikai.domain.download.parallelSourcesFor // RK
import reikai.domain.download.readableDownloads // RK
import reikai.domain.download.withChapterFiles // RK
import reikai.domain.entry.EntryId
import reikai.domain.library.StoredType // RK
import reikai.domain.manga.MangaPreferences
import reikai.domain.source.SourceKey
import reikai.util.endsCaller // RK
import reikai.util.logFailure // RK
import reikai.util.runCatchingCancellable
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.util.lang.launchIO
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.core.common.util.system.ImageUtil
import tachiyomi.core.common.util.system.logcat
import tachiyomi.core.metadata.comicinfo.COMIC_INFO_FILE
import tachiyomi.core.metadata.comicinfo.ComicInfo
import tachiyomi.domain.category.interactor.GetCategories
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.download.service.DownloadPreferences
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.domain.track.interactor.GetTracks
import tachiyomi.i18n.MR
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.random.Random

/**
 * This class is the one in charge of downloading chapters.
 *
 * Its queue contains the list of chapters to download.
 */
@Inject
@SingleIn(AppScope::class)
class Downloader(
    @AppCoroutineScope private val scope: CoroutineScope,
    private val context: Context,
    private val provider: DownloadProvider,
    private val cache: DownloadCache,
    private val sourceManager: SourceManager,
    private val chapterCache: ChapterCache,
    private val downloadPreferences: DownloadPreferences,
    private val xml: XML,
    private val getCategories: GetCategories,
    private val getTracks: GetTracks,
    private val store: DownloadStore,
    private val notifier: DownloadNotifier,
    private val mangaPreferences: MangaPreferences, // RK
    private val sourceContacts: SourceContacts, // RK
    // RK: deferred, since pre-translation reaches back to the download manager through the translation queue
    private val chapterSaved: () -> ChapterSaved,
    private val fileGuard: ChapterFileGuard, // RK
) {

    /**
     * Queue where active downloads are kept.
     */
    private val _queueState = MutableStateFlow<List<Download>>(emptyList())
    val queueState = _queueState.asStateFlow()

    // Held by every start, stop and queue edit, which come from the main thread, the download worker and the
    // deletion jobs, so a check of isRunning can't interleave with another caller's start or stop
    private val lock = Mutex()

    // Kept when canceled, so the next job can wait for it to finish
    @Volatile
    private var downloaderJob: Job? = null

    /**
     * Whether the downloader is running.
     */
    val isRunning: Boolean
        get() = downloaderJob?.isActive ?: false

    /**
     * Whether the downloader is paused
     */
    // RK --> a flow behind the flag, so the queue screen sees a pause no status change reports
    private val pausedState = MutableStateFlow(false)
    val pausedChanges = pausedState.asStateFlow()

    var isPaused: Boolean
        get() = pausedState.value
        set(value) {
            pausedState.value = value
        }
    // RK <--

    // RK: completes once the persisted queue has been restored on startup. A resume triggered by
    // WorkManager after a force-kill awaits this, so it doesn't check the still-empty queue before
    // the async restore lands and give up, which left downloads stuck in QUEUE but not running.
    private val queueRestored = CompletableDeferred<Unit>()

    init {
        scope.launch(Dispatchers.Main, CoroutineStart.UNDISPATCHED) {
            // RK: a failed restore still releases whoever awaits it
            try {
                addAllToQueue(withIOContext { store.restore() })
            } finally {
                queueRestored.complete(Unit)
            }
        }
    }

    // RK: chapters finished per manga while it stayed queued, read by the download queue's cards.
    val completions = SeriesCompletions()

    // RK: suspends until the startup queue restore has finished.
    suspend fun awaitQueueRestored() = queueRestored.await()

    // RK: true only once the restored queue is in queueState, which is updated before this completes
    val isQueueRestored: Boolean get() = queueRestored.isCompleted

    // RK --> Removing a job from the queue cancels it, but blocking page writes can still be running.
    private val writers = ConcurrentHashMap<Job, Long>()
    internal fun isWriting(chapterId: Long) = writers.containsValue(chapterId)
    // RK <--

    /**
     * Starts the downloader. It doesn't do anything if it's already running or there isn't anything
     * to download.
     *
     * @return true if the downloader is started, false otherwise.
     */
    suspend fun start(): Boolean = lock.withLock { startLocked() }

    /**
     * Stops the downloader.
     */
    suspend fun stop(reason: String? = null) = lock.withLock { stopLocked(reason) }

    // Download jobs check these under the lock: by the time they get it, chapters may have been queued or the
    // downloader stopped and started again, and that newer run must not be stopped
    private suspend fun stopIfFinished(owner: Job) = lock.withLock {
        if (downloaderJob === owner && owner.isActive && areAllDownloadsFinished()) stopLocked()
    }

    private suspend fun stopIfCurrent(owner: Job) = lock.withLock {
        if (downloaderJob === owner && owner.isActive) stopLocked()
    }

    /**
     * Pauses and stops the downloader, keeping the queue for a later start
     */
    suspend fun pause() = lock.withLock {
        pauseLocked()
        stopLocked()
    }

    /**
     * Removes everything from the queue.
     */
    suspend fun clearQueue() = lock.withLock {
        cancelDownloaderJob()

        internalClearQueue()
        completions.clear() // RK
        notifier.dismissProgress()
    }

    private fun startLocked(): Boolean {
        if (isRunning || queueState.value.isEmpty()) {
            return false
        }

        val pending = queueState.value.filter { it.status != Download.State.DOWNLOADED }
        pending.forEach { if (it.status != Download.State.QUEUE) it.status = Download.State.QUEUE }
        pending.forEach { it.failure = null } // RK: a retry does not keep the last attempt's reason

        isPaused = false

        launchDownloaderJob()

        return pending.isNotEmpty()
    }

    private fun stopLocked(reason: String? = null) {
        cancelDownloaderJob()

        // RK -->
        // A transient failure (no network, or wifi-only while on mobile data) shouldn't error the
        // in-flight chapter and strand the progress notification. Re-queue it and show the
        // resumable Paused notification instead of a dead-end warning. DownloadWorker keeps its
        // network monitor alive and resumes when connectivity returns.
        if (reason != null && queueState.value.isNotEmpty()) { // an emptied queue has nothing to resume, so it stops
            queueState.value
                .filter { it.status == Download.State.DOWNLOADING }
                .forEach { it.status = Download.State.QUEUE }
            isPaused = true
            notifier.onNetworkPause(reason)
            return
        }
        // RK <--

        queueState.value
            .filter { it.status == Download.State.DOWNLOADING }
            .forEach { it.status = Download.State.ERROR }

        if (isPaused && queueState.value.isNotEmpty()) {
            notifier.onPaused()
        } else {
            notifier.onComplete()
        }

        isPaused = false
    }

    private fun pauseLocked() {
        cancelDownloaderJob()
        queueState.value
            .filter { it.status == Download.State.DOWNLOADING }
            .forEach { it.status = Download.State.QUEUE }
        isPaused = true
    }

    /**
     * Prepares the subscriptions to start downloading.
     */
    private fun launchDownloaderJob() {
        if (isRunning) return

        val previousJob = downloaderJob
        downloaderJob = scope.launch {
            // Page writes block, so a canceled job can still be writing the pages this one would start on. Not
            // cancelable, so a job canceled while waiting still finishes after the one before it.
            withContext(NonCancellable) { previousJob?.join() }
            val owner = coroutineContext.job

            val activeDownloadsFlow = combine(
                queueState,
                downloadPreferences.parallelSourceLimit.changes(),
            ) { a, b -> a to b }.transformLatest { (queue, parallelCount) ->
                while (true) {
                    val activeDownloads = queue.asSequence()
                        // Ignore completed downloads, leave them in the queue
                        .filter { it.status.value <= Download.State.DOWNLOADING.value }
                        .groupBy { it.source }
                        .toList()
                        .take(parallelSourcesFor(parallelCount)) // RK: a restored backup can hold any value
                        .map { (_, downloads) -> downloads.first() }
                    emit(activeDownloads)

                    if (activeDownloads.isEmpty()) break
                    // Suspend until a download enters the ERROR state
                    val activeDownloadsErroredFlow =
                        combine(activeDownloads.map(Download::statusFlow)) { states ->
                            states.contains(Download.State.ERROR)
                        }.filter { it }
                    activeDownloadsErroredFlow.first()
                }
            }
                .distinctUntilChanged()

            // Use supervisorScope to cancel child jobs when the downloader job is cancelled
            supervisorScope {
                val sourceJobs = mutableMapOf<HttpSource, Job>()
                val downloadJobs = ConcurrentHashMap<Download, Job>()

                // A source runs several of its chapters at once, so a removed one is stopped by itself
                launch {
                    queueState.collect { queue ->
                        downloadJobs.keys.filter { it !in queue }.forEach { downloadJobs.remove(it)?.cancel() }
                    }
                }

                activeDownloadsFlow.collectLatest { activeDownloads ->
                    val activeSources = activeDownloads.map { it.source }
                    val sourceJobsToStop = sourceJobs.filter { it.key !in activeSources }
                    sourceJobsToStop.forEach { (source, job) ->
                        job.cancel()
                        sourceJobs.remove(source)
                    }

                    val sourcesToStart = activeSources.filter { it !in sourceJobs }
                    sourcesToStart.forEach { source ->
                        sourceJobs[source] = launchSourceJob(source, downloadJobs, owner)
                    }
                }
            }
        }
    }

    /**
     * Downloads the queued chapters of [source] in queue order. They share the source's page slots, and the next
     * chapter starts once every page of the current one has a slot, so slots don't sit idle while a chapter's last
     * pages finish and it's archived.
     */
    private fun CoroutineScope.launchSourceJob(
        source: HttpSource,
        downloadJobs: MutableMap<Download, Job>,
        owner: Job,
    ) = launchIO {
        val slots = Semaphore(parallelPagesFor(downloadPreferences.parallelPageLimit.get())) // RK: as the source limit
        val pace = SourcePace() // RK
        while (true) {
            // RK: a source an update or an earlier run reached moments ago waits out its delay first; Off never waits
            delay(sourceContacts.waitBefore(SourceKey.Manga(source.id), paceFloor(source)))
            // A canceled job can mark a chapter as downloading after it's been reset, so that counts as waiting too
            val download = queueState
                .map { queue ->
                    queue.firstOrNull {
                        it.source == source &&
                            (it.status == Download.State.QUEUE || it.status == Download.State.DOWNLOADING) &&
                            it !in downloadJobs
                    }
                }
                .filterNotNull()
                .first()
            val pagesStarted = CompletableDeferred<Unit>()
            val job = launchDownloadJob(download, slots, pagesStarted, owner)
            downloadJobs[download] = job
            // RK: as the chapter ends, even when its own end stops the downloader and cancels this loop
            job.invokeOnCompletion { sourceContacts.record(SourceKey.Manga(source.id)) }
            job.invokeOnCompletion {
                downloadJobs.remove(download, job)
                // A job canceled before it starts never reaches its finally block
                pagesStarted.complete(Unit)
            }
            pagesStarted.await()
            // RK --> a delay above Off lets the chapter finish, then paces by the rule novels share, so the
            // wait is a real gap; Off keeps the overlap above exactly as upstream runs it
            val floorMs = paceFloor(source)
            if (floorMs > 0L) job.join()
            val succeeded = download.status != Download.State.ERROR
            delay(pace.waitAfter(source.id.toString(), succeeded, floorMs, hasQueuedFrom(source), Random.nextDouble()))
            // RK <--
        }
    }

    // RK --> the source's delay between chapters: its own, or the global one
    private fun paceFloor(source: HttpSource): Long = DownloadPacing.floorFor(
        source.id.toString(),
        mangaPreferences.downloadChapterDelayMs().get(),
        DownloadPacing.parse(mangaPreferences.downloadSourceDelays().get()),
        minimumMs = 0L,
    )

    private fun hasQueuedFrom(source: HttpSource) =
        queueState.value.any { it.source == source && it.status == Download.State.QUEUE }
    // RK <--

    private fun CoroutineScope.launchDownloadJob(
        download: Download,
        slots: Semaphore,
        pagesStarted: CompletableDeferred<Unit>,
        owner: Job,
    ) = launchIO {
        try {
            // Removed from the queue between being picked and starting
            if (download !in queueState.value) return@launchIO

            // RK -->
            val writer = coroutineContext.job
            writers[writer] = download.chapter.id
            try {
                downloadChapter(download, slots, pagesStarted)
            } finally {
                writers.remove(writer)
            }
            // RK <--

            // Remove successful download from queue
            if (download.status == Download.State.DOWNLOADED) {
                // RK -->
                completions.record(download.manga.id)
                // Told before it leaves the queue, and never failing it: only the chapter's translation is lost
                runCatchingCancellable {
                    val chapter = download.chapter
                    chapterSaved().saved(EntryId.Manga(download.manga.id), chapter.id, chapter.sourceOrder)
                }.onFailure { logcat(LogPriority.WARN, it) { "Queueing a downloaded chapter's translation failed" } }
                // RK <--
                removeFromQueue(download)
            }
            stopIfFinished(owner)
        } catch (e: Throwable) {
            if (e.endsCaller()) throw e // RK
            logFailure(e) { "Chapter download failed" } // RK
            notifier.onError(e.message)
            stopIfCurrent(owner)
        } finally {
            // Also when the chapter fails before its pages, so the source moves on to the next one
            pagesStarted.complete(Unit)
        }
    }

    /**
     * Destroys the downloader subscriptions.
     */
    private fun cancelDownloaderJob() {
        downloaderJob?.cancel()
    }

    /**
     * Creates a download object for every chapter and adds them to the downloads queue.
     *
     * @param manga the manga of the chapters to download.
     * @param chapters the list of chapters to download.
     * @param autoStart whether to start the downloader after enqueing the chapters.
     * @return true if the downloader should be started.
     */
    suspend fun queueChapters(manga: Manga, chapters: List<Chapter>, autoStart: Boolean): Boolean {
        if (chapters.isEmpty()) return false

        val source = sourceManager.get(manga.source) as? HttpSource ?: return false
        val wasEmpty = queueState.value.isEmpty()
        val chaptersToQueue = withIOContext {
            // RK --> A reserved filename cannot complete another chapter's queue request.
            val found = provider.findDownloadedChapterIds(chapters, manga, source)
            val downloadedChapterIds = fileGuard.readableDownloads(
                StoredType.MANGA,
                manga.downloadOwner(),
                chapters.filter {
                    it.id in found
                }.map { it.downloadRelease() },
            )
            // RK <--
            val queuedChapterIds = queueState.value.mapTo(HashSet()) { it.chapter.id }
            chapters
                // Filter out those already downloaded.
                .filter { it.id !in downloadedChapterIds }
                .asSequence()
                // Add chapters to queue from the start.
                .sortedByDescending { it.sourceOrder }
                // Filter out those already enqueued.
                .filter { it.id !in queuedChapterIds }
                // Create a download for each one.
                .map { Download(source, manga, it) }
                .toList()
        }

        // RK -->
        // A failed chapter asked for again goes back to waiting, as a novel's does. Upstream retries
        // failures only when the downloader starts, which a busy one never does, so that one is
        // restarted the way a queue edit restarts it.
        val askedChapterIds = chapters.mapTo(HashSet()) { it.id }
        val retried = queueState.value.filter { download ->
            download.status == Download.State.ERROR && download.chapter.id in askedChapterIds
        }
        retried.forEach {
            it.status = Download.State.QUEUE
            it.failure = null
        }
        if (autoStart && retried.isNotEmpty()) editQueue {}
        // RK <--

        if (chaptersToQueue.isNotEmpty()) {
            addAllToQueue(chaptersToQueue)

            // Start downloader if needed
            if (autoStart && wasEmpty) {
                val queuedDownloads = queueState.value.count { it.source !is UnmeteredSource }
                val maxDownloadsFromSource = queueState.value
                    .groupBy { it.source }
                    .filterKeys { it !is UnmeteredSource }
                    .maxOfOrNull { it.value.size }
                    ?: 0
                if (
                    queuedDownloads > DOWNLOADS_QUEUED_WARNING_THRESHOLD ||
                    maxDownloadsFromSource > CHAPTERS_PER_SOURCE_QUEUE_WARNING_THRESHOLD
                ) {
                    notifier.onWarning(
                        context.stringResource(
                            MR.strings.download_queue_size_warning,
                            context.stringResource(MR.strings.app_name),
                        ),
                        WARNING_NOTIF_TIMEOUT_MS,
                        NotificationHandler.openUrl(context, LibraryUpdateNotifier.HELP_WARNING_URL),
                    )
                }
                // RK: no early return, the start rule below decides
            }
        }
        // RK: (re)start whenever the downloader isn't already running, not only on an empty queue,
        // so a leftover errored or paused download at the head of the queue cannot leave newly added
        // chapters stuck until a manual resume. A chapter queued again after failing starts it the same way.
        return autoStart && !isRunning && (chaptersToQueue.isNotEmpty() || retried.isNotEmpty())
    }

    // RK --> the release can disappear or move while a download is queued or in flight
    private suspend fun destination(download: Download): String? {
        val access = fileGuard.inspect(
            StoredType.MANGA,
            download.manga.downloadOwner(),
            listOf(download.chapter.downloadRelease()),
        )
        if (!access.writable(download.chapter.id)) return null
        return access.destinations[download.chapter.id] ?: with(download.chapter) {
            provider.getChapterDirName(name, scanlator, url)
        }
    }
    // RK <--

    /**
     * Downloads a chapter.
     *
     * @param download the chapter to be downloaded.
     * @param slots the page download slots of the chapter's source.
     * @param pagesStarted completed once every page has a slot.
     */
    private suspend fun downloadChapter(download: Download, slots: Semaphore, pagesStarted: CompletableDeferred<Unit>) {
        // RK -->
        // A failed attempt may be set aside while retry is queued. Check its binding after that handoff.
        val chapterDirname = withChapterFiles(StoredType.MANGA, fileGuard.titleFolder(download.manga.title)) {
            destination(download)
        }
        if (chapterDirname == null) {
            val replacement = store.retitled(download)
            val old = download.chapter
            if (replacement == null || (
                    old.url != replacement.chapter.url && !fileGuard.verifiedMove(
                        StoredType.MANGA,
                        download.manga.downloadOwner(),
                        old.id,
                        old.url,
                        replacement.chapter.url,
                    )
                    )
            ) {
                fail(download, context.stringResource(MR.strings.chapter_not_found))
            } else {
                // The chapter is also a job-map key. Replace it, then let the next job validate the new name.
                _queueState.update { queue -> queue.map { if (it === download) replacement else it } }
            }
            return
        }
        // RK <--
        val initialDir = provider.getMangaDir(download.manga.title, download.source).getOrElse { e ->
            // RK
            fail(download, e.message) // RK
            return
        }

        val availSpace = DiskUtil.getAvailableStorageSpace(initialDir) // RK
        if (!hasRoomToDownload(availSpace)) { // RK: the floor novels share
            fail(download, context.stringResource(MR.strings.download_insufficient_space)) // RK
            return
        }

        // Being stopped after the download is moved into place but before it's indexed leaves a finished download
        // on disk that is still queued, and downloading it again would save a second copy next to it
        if (initialDir.findFile("$chapterDirname.cbz") != null || initialDir.findFile(chapterDirname) != null) { // RK
            // RK -->
            withChapterFiles(StoredType.MANGA, fileGuard.titleFolder(download.manga.title)) {
                if (destination(download) != chapterDirname) {
                    fail(download, context.stringResource(MR.strings.chapter_not_found))
                    return@withChapterFiles
                }
                initialDir.findFile(chapterDirname + TMP_DIR_SUFFIX)?.delete()
                cache.addChapter(chapterDirname, initialDir, download.manga)
                download.status = Download.State.DOWNLOADED
            }
            // RK <--
            return
        }

        try {
            // If the page list already exists, start from the file
            val pageList = download.pages ?: run {
                // Otherwise, pull page list from network and add them to download object
                val pages = download.source.getPageList(download.chapter.toSChapter())

                if (pages.isEmpty()) {
                    throw Exception(context.stringResource(MR.strings.page_list_empty_error))
                }
                // Don't trust index from source
                val reIndexedPages = pages.mapIndexed { index, page -> Page(index, page.url, page.imageUrl) }
                download.pages = reIndexedPages
                reIndexedPages
            }

            // RK --> The last saved chapter and its empty parent can disappear during the network call.
            val (mangaDir, tmpDir) = withChapterFiles(StoredType.MANGA, fileGuard.titleFolder(download.manga.title)) {
                if (destination(download) != chapterDirname) {
                    fail(download, context.stringResource(MR.strings.chapter_not_found))
                    return@withChapterFiles null
                }
                val folder = provider.getMangaDir(download.manga.title, download.source).getOrThrow()
                folder to checkNotNull(folder.createDirectory(chapterDirname + TMP_DIR_SUFFIX))
            } ?: return
            // RK <--
            download.status = Download.State.DOWNLOADING

            // Start downloading images, consider we can have downloaded images already
            coroutineScope {
                pageList.forEach { page ->
                    slots.acquire()
                    // Released on completion, since a page canceled before it starts never runs its body
                    // RK: coroutine helper in place of upstream's raw dispatcher
                    launchIO {
                        // Fetch image URL if necessary
                        if (page.imageUrl.isNullOrEmpty()) {
                            page.status = Page.State.LoadPage
                            try {
                                page.imageUrl = download.source.getImageUrl(page)
                            } catch (e: Throwable) {
                                page.status = Page.State.Error(e)
                            }
                        }

                        getOrDownloadImage(page, download, tmpDir)
                        notifier.onProgressChange(download)
                    }.invokeOnCompletion { slots.release() }
                }
                pagesStarted.complete(Unit)
            }

            // Do after download completes

            if (!isDownloadSuccessful(download, tmpDir)) {
                // RK: the first failed page's reason stands for the chapter
                download.failure = pageList.firstNotNullOfOrNull { (it.status as? Page.State.Error)?.error?.message }
                download.status = Download.State.ERROR
                return
            }

            createComicInfoFile(
                tmpDir,
                download.manga,
                download.chapter,
                download.source,
            )

            // RK --> never hold the file lock during a network request
            withChapterFiles(StoredType.MANGA, fileGuard.titleFolder(download.manga.title)) {
                if (destination(download) != chapterDirname) {
                    fail(download, context.stringResource(MR.strings.chapter_not_found))
                    return@withChapterFiles
                }
                // Only rename the directory if it's downloaded
                // Compare with the complete pages before archiving removes the individual files.
                val _ = runCatchingCancellable { fileGuard.removeCopiedPartial(mangaDir, tmpDir, download.chapter.id) }
                // RK: FinishedChapterFolder in place of upstream's archiveChapter and bare rename, which deleted the
                // pages after an archive made from a short listing or left under its unfinished name
                FinishedChapterFolder.place(
                    context = context,
                    mangaDir = mangaDir,
                    name = chapterDirname,
                    folder = tmpDir,
                    pageCount = pageList.size,
                    archive = { zip: UniFile, files: List<UniFile> ->
                        ZipWriter(context, zip).use { writer ->
                            files.forEach(writer::write)
                            writer.finish()
                        }
                    }.takeIf { downloadPreferences.saveChaptersAsCBZ.get() },
                )
                cache.addChapter(chapterDirname, mangaDir, download.manga)

                DiskUtil.createNoMediaFile(tmpDir, context)

                download.status = Download.State.DOWNLOADED
            }
            // RK <--
        } catch (error: Throwable) {
            if (error.endsCaller()) throw error // RK
            // If the page list threw, it will resume here
            logFailure(error) { "Chapter download failed" } // RK
            fail(download, error.message) // RK
        }
    }

    // RK -->

    /**
     * Fails [download] and tells the user. The status goes last: it is what makes the downloader job
     * cancel this download, and the notice suspends for the adult verdict. Set first, the download is
     * cancelled inside the notice and never reaches the check that stops a downloader with nothing
     * left to run, so every later start is refused as already running.
     */
    private suspend fun fail(download: Download, reason: String?) {
        download.failure = reason
        notifier.onError(reason, download.chapter.name, download.manga)
        download.status = Download.State.ERROR
    }
    // RK <--

    /**
     * Gets the image from the filesystem if it exists or downloads it otherwise.
     *
     * @param page the page to download.
     * @param download the download of the page.
     * @param tmpDir the temporary directory of the download.
     */
    private suspend fun getOrDownloadImage(page: Page, download: Download, tmpDir: UniFile) {
        // If the image URL is empty, do nothing
        if (page.imageUrl == null) {
            return
        }

        val digitCount = (download.pages?.size ?: 0).toString().length.coerceAtLeast(3)
        val filename = "%0${digitCount}d".format(Locale.ENGLISH, page.index + 1)

        // Try to find the image file
        val imageFile = tmpDir.listFiles()?.firstOrNull {
            isDownloadedPageImage(it.name ?: return@firstOrNull false, filename)
        }

        try {
            // If the image is already downloaded, do nothing. Otherwise download from network
            val file = when {
                imageFile != null -> imageFile
                else -> copyImageFromCache(page.imageUrl!!, tmpDir, filename)
                    ?: downloadImage(page, download.source, tmpDir, filename)
            }

            // When the page is ready, set page path, progress (just in case) and status
            page.uri = file.uri
            page.progress = 100
            page.status = Page.State.Ready
        } catch (e: Throwable) {
            if (e.endsCaller()) throw e // RK
            // A cancelled image call fails its read with an IOException
            currentCoroutineContext().ensureActive()
            // Mark this page as error and allow to download the remaining
            page.progress = 0
            page.status = Page.State.Error(e)
            notifier.onError(e.message, download.chapter.name, download.manga) // RK
        }
    }

    /**
     * Downloads the image from network to a file in tmpDir.
     *
     * @param page the page to download.
     * @param source the source of the page.
     * @param tmpDir the temporary directory of the download.
     * @param filename the filename of the image.
     */
    private suspend fun downloadImage(page: Page, source: HttpSource, tmpDir: UniFile, filename: String): UniFile {
        page.status = Page.State.DownloadImage
        page.progress = 0
        return flow {
            val file = tmpDir.findFile("$filename.tmp")
                ?: tmpDir.createFile("$filename.tmp")!!

            try {
                // RK -->
                // A resume is appended only when it continues the bytes on disk: a source that decrypts its
                // images decodes the shortened answer from its own start (ResumedImageDownload).
                ResumedImageDownload.write(
                    existingSize = file.length(),
                    stored = { from ->
                        file.openInputStream().source().buffer().use {
                            it.skip(from)
                            it.readByteArray()
                        }
                    },
                    fetch = { from -> source.getImage(page, from) },
                    open = { append -> file.openOutputStream(append) },
                ).use {
                    // RK <--
                    val extension = getImageExtension(it, file)
                    file.renameTo("$filename.$extension")
                }
            } catch (e: HttpException) {
                if (e.code == 416) {
                    file.delete()
                }
                throw e
            }
            emit(file)
        }
            // Retry 3 times, waiting 2, 4 and 8 seconds between attempts.
            .retryWhen { _, attempt ->
                // RK: the schedule the novel downloader runs too
                if (attempt < DownloadRetry.MAX_RETRIES) {
                    delay(DownloadRetry.delayBefore(attempt.toInt()))
                    true
                } else {
                    false
                }
            }
            .first()
    }

    /**
     * Copies the image from cache to file in tmpDir, or returns null when it isn't cached.
     *
     * @param imageUrl the url of the image.
     * @param tmpDir the temporary directory of the download.
     * @param filename the filename of the image.
     */
    private suspend fun copyImageFromCache(imageUrl: String, tmpDir: UniFile, filename: String): UniFile? {
        val tmpFile = chapterCache.openImage(imageUrl)?.use { input ->
            // Delete temp file if it exists
            tmpDir.findFile("$filename.tmp")?.delete()
            tmpDir.createFile("$filename.tmp")!!.also { tmpFile ->
                tmpFile.openOutputStream().use { output ->
                    input.copyTo(output)
                }
            }
        } ?: return null
        chapterCache.removeImage(imageUrl)
        val extension = tmpFile.openInputStream().use { ImageUtil.findImageType(it) } ?: return tmpFile
        tmpFile.renameTo("$filename.${extension.extension}")
        return tmpFile
    }

    /**
     * Returns the extension of the downloaded image from the network response, or if it's null,
     * analyze the file. If everything fails, assume it's a jpg.
     *
     * @param response the network response of the image.
     * @param file the file where the image is already downloaded.
     */
    private fun getImageExtension(response: Response, file: UniFile): String {
        val mime = response.body.contentType()?.run { if (type == "image") "image/$subtype" else null }
        return ImageUtil.getExtensionFromMimeType(mime) { file.openInputStream() }
    }

    /**
     * Checks if the download was successful.
     *
     * @param download the download to check.
     * @param tmpDir the directory where the download is currently stored.
     */
    private fun isDownloadSuccessful(
        download: Download,
        tmpDir: UniFile,
    ): Boolean {
        // Page list hasn't been initialized
        val downloadPageCount = download.pages?.size ?: return false

        // Ensure that all pages have been downloaded
        if (download.downloadedImages != downloadPageCount) {
            return false
        }

        // Ensure that the chapter folder has all the pages
        // RK: counted by the rule that checks the archive's own listing
        val downloadedImagesCount = FinishedChapterFolder.countPages(tmpDir.listFiles().orEmpty().toList())
        return downloadedImagesCount == downloadPageCount
    }

    /**
     * Checks if the file name matches a downloaded page image.
     *
     * @param fileName Name of the file to check
     * @param pagePrefix Expected page prefix (e.g., "001")
     */
    private fun isDownloadedPageImage(fileName: String, pagePrefix: String): Boolean =
        !fileName.endsWith(".tmp") && (
            fileName.startsWith("$pagePrefix.") ||
                fileName.startsWith("${pagePrefix}__001") // RK: no dot, so a split page's suffix may run straight on
            )

    // RK: archiveChapter is FinishedChapterFolder.place now

    /**
     * Creates a ComicInfo.xml file inside the given directory.
     */
    private suspend fun createComicInfoFile(
        dir: UniFile,
        manga: Manga,
        chapter: Chapter,
        source: HttpSource,
    ) {
        val categories = getCategories.await(manga.id).map { it.name.trim() }.takeUnless { it.isEmpty() }
        val urls = getTracks.await(manga.id)
            .mapNotNull { track ->
                track.remoteUrl.takeUnless { url -> url.isBlank() }?.trim()
            }
            .plus(source.getChapterUrl(chapter.toSChapter()).trim())
            .plus(manga.details.externalLinks.map { it.url.trim().replace(" ", "%20") }) // RK
            .distinct()

        val comicInfo = getComicInfo(
            manga,
            chapter,
            urls,
            categories,
            source.name,
            pageCount = dir.listFiles().orEmpty().count { it.name != COMIC_INFO_FILE }, // RK
        )

        // Remove the old file
        dir.findFile(COMIC_INFO_FILE)?.delete()
        dir.createFile(COMIC_INFO_FILE)!!.openOutputStream().use {
            val comicInfoString = xml.encodeToString(ComicInfo.serializer(), comicInfo)
            it.write(comicInfoString.toByteArray())
        }
    }

    /**
     * Returns true if all the queued downloads are in DOWNLOADED or ERROR state.
     */
    private fun areAllDownloadsFinished(): Boolean {
        return queueState.value.none { it.status.value <= Download.State.DOWNLOADING.value }
    }

    private fun addAllToQueue(downloads: List<Download>) {
        _queueState.update { queue ->
            // Callers filter off the queue's thread, so a chapter may have been queued in the meantime
            val queuedChapterIds = queue.mapTo(HashSet()) { it.chapter.id }
            val toAdd = downloads.filter { it.chapter.id !in queuedChapterIds }
            toAdd.forEach { download ->
                download.status = Download.State.QUEUE
            }
            store.addAll(toAdd)
            queue + toAdd
        }
    }

    private fun removeFromQueue(download: Download) {
        _queueState.update {
            store.remove(download)
            if (download.status == Download.State.DOWNLOADING || download.status == Download.State.QUEUE) {
                download.status = Download.State.NOT_DOWNLOADED
            }
            it - download
        }
        completions.retainOnly(queueState.value.mapTo(HashSet()) { it.manga.id }) // RK
    }

    private inline fun removeFromQueueIf(predicate: (Download) -> Boolean) {
        _queueState.update { queue ->
            val downloads = queue.filter { predicate(it) }
            store.removeAll(downloads)
            downloads.forEach { download ->
                if (download.status == Download.State.DOWNLOADING || download.status == Download.State.QUEUE) {
                    download.status = Download.State.NOT_DOWNLOADED
                }
            }
            queue - downloads
        }
        completions.retainOnly(queueState.value.mapTo(HashSet()) { it.manga.id }) // RK
    }

    private fun removeFromQueue(chapters: List<Chapter>) {
        val chapterIds = chapters.map { it.id }
        removeFromQueueIf { it.chapter.id in chapterIds }
    }

    // RK: removeFromQueue(manga) is DownloadManager.removeQueuedManga now

    private fun internalClearQueue() {
        _queueState.update {
            it.forEach { download ->
                if (download.status == Download.State.DOWNLOADING || download.status == Download.State.QUEUE) {
                    download.status = Download.State.NOT_DOWNLOADED
                }
            }
            store.clear()
            emptyList()
        }
    }

    /**
     * Replaces the queue with [transform] applied to the current queue. It runs under the lock, so downloads
     * queued or removed meanwhile aren't lost to a stale copy of the queue.
     */
    suspend fun updateQueue(transform: (List<Download>) -> List<Download>) = editQueue {
        // RK: the rewrite below clears the store, which before the restore has read it loses the saved queue
        queueRestored.await()
        // One update, since chapters are queued without the lock
        _queueState.update { queue ->
            val downloads = transform(queue).distinctBy { it.chapter.id }
            val kept = downloads.mapTo(HashSet()) { it.chapter.id }
            queue.forEach { download ->
                if (download.chapter.id !in kept &&
                    (download.status == Download.State.DOWNLOADING || download.status == Download.State.QUEUE)
                ) {
                    download.status = Download.State.NOT_DOWNLOADED
                }
            }
            downloads.forEach { it.status = Download.State.QUEUE }
            store.clear()
            store.addAll(downloads)
            downloads
        }
    }

    /**
     * Removes [chapters] from the queue, keeping the state of the downloads that stay.
     */
    suspend fun dequeue(chapters: List<Chapter>) = editQueue {
        // RK: only a live download's saved row is removed, so one still waiting in the restore came back
        queueRestored.await()
        removeFromQueue(chapters)
    }

    private suspend inline fun editQueue(edit: () -> Unit) = lock.withLock {
        val wasRunning = isRunning
        if (wasRunning) pauseLocked()

        edit()

        if (wasRunning) {
            if (queueState.value.isEmpty()) {
                stopLocked()
            } else {
                val _ = startLocked()
            }
        }
    }

    companion object {
        const val TMP_DIR_SUFFIX = "_tmp"
        const val WARNING_NOTIF_TIMEOUT_MS = 30_000L
        const val CHAPTERS_PER_SOURCE_QUEUE_WARNING_THRESHOLD = 15
        private const val DOWNLOADS_QUEUED_WARNING_THRESHOLD = 30
    }
}

// RK: MIN_DISK_SPACE lives in reikai.domain.download.hasRoomToDownload, shared with novels
