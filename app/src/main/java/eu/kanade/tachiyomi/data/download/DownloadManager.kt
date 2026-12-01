package eu.kanade.tachiyomi.data.download

import android.content.Context
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.data.download.model.Download
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.online.HttpSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first // RK
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.onStart
import logcat.LogPriority
import reikai.data.dedupe.DownloadFolderMerge // RK
import reikai.domain.download.deletableDownloads // RK
import reikai.domain.download.movesDownloadFolder // RK
import reikai.domain.download.removableDownloads // RK
import reikai.domain.download.sharesDownloadFolder // RK
import reikai.domain.source.SourceTitlesRepository // RK
import reikai.storage.deleteIfEmpty // RK
import reikai.storage.folderRecovering // RK
import reikai.storage.listOrNull // RK
import reikai.storage.rename // RK
import reikai.util.inOrderOf // RK
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.storage.extension
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.core.common.util.system.ImageUtil
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.category.interactor.GetCategories
import tachiyomi.domain.chapter.interactor.GetChapter
import tachiyomi.domain.chapter.interactor.GetChaptersByMangaId // RK
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.download.service.DownloadPreferences
import tachiyomi.domain.manga.interactor.GetManga
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.source.repository.StubSourceRepository // RK
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.i18n.MR

/**
 * This class is used to manage chapter downloads in the application. It must be instantiated once
 * and retrieved through dependency injection. You can use this class to queue new chapters or query
 * downloaded chapters.
 */
@Inject
@SingleIn(AppScope::class)
class DownloadManager(
    private val context: Context,
    private val provider: DownloadProvider,
    private val cache: DownloadCache,
    private val getCategories: GetCategories,
    private val getManga: GetManga,
    private val getChapter: GetChapter,
    private val sourceManager: SourceManager,
    private val downloadPreferences: DownloadPreferences,
    private val downloader: Downloader,
    private val pendingDeleter: DownloadPendingDeleter,
    private val sourceTitles: SourceTitlesRepository, // RK
    private val getChaptersByMangaId: GetChaptersByMangaId, // RK
    private val stubSources: StubSourceRepository, // RK
) {

    val queueState
        get() = downloader.queueState

    // RK: lets the download queue tell a queue read before the startup restore landed from one read after
    val isQueueRestored: Boolean get() = downloader.isQueueRestored

    val isDownloaderRunning
        get() = DownloadWorker.isRunningFlow(context)

    /**
     * Starts the download worker, which runs the downloader.
     */
    fun startDownloads() {
        if (downloader.isRunning) return

        DownloadWorker.start(context)
    }

    /**
     * Tells the downloader to pause downloads.
     */
    suspend fun pauseDownloads() {
        downloader.pause()
    }

    /**
     * Empties the download queue.
     */
    suspend fun clearQueue() {
        downloader.clearQueue()
        downloader.stop()
    }

    /**
     * Returns the download from queue if the chapter is queued for download
     * else it will return null which means that the chapter is not queued for download
     *
     * @param chapterId the chapter to check.
     */
    fun getQueuedDownloadOrNull(chapterId: Long): Download? {
        return queueState.value.find { it.chapter.id == chapterId }
    }

    /**
     * Returns the queued downloads by chapter id, for looking up many chapters at once.
     */
    fun getQueuedDownloadsByChapterId(): Map<Long, Download> {
        return queueState.value.associateBy { it.chapter.id }
    }

    suspend fun startDownloadNow(chapterId: Long) {
        // If not in queue try to start a new download
        val toAdd = getQueuedDownloadOrNull(chapterId) ?: downloadFromChapterId(chapterId) ?: return
        downloader.updateQueue { queue ->
            val (existing, others) = queue.partition { it.chapter.id == chapterId }
            listOf(existing.firstOrNull() ?: toAdd) + others
        }
        startDownloads()
    }

    private suspend fun downloadFromChapterId(chapterId: Long): Download? {
        val chapter = getChapter.await(chapterId) ?: return null
        val manga = getManga.await(chapter.mangaId) ?: return null
        val source = sourceManager.get(manga.source) as? HttpSource ?: return null

        return Download(source, manga, chapter)
    }

    /**
     * Reorders the download queue.
     *
     * @param downloads the queue in its new order. Downloads that left the queue since are dropped, and ones
     * that joined it are kept at the end.
     */
    suspend fun reorderQueue(downloads: List<Download>) {
        // RK: the novel queue's rule, through the one kernel both reorders share
        downloader.updateQueue { queue -> queue.inOrderOf(downloads.map { it.chapter.id }) { it.chapter.id } }
    }

    /**
     * Tells the downloader to enqueue the given list of chapters.
     *
     * @param manga the manga of the chapters.
     * @param chapters the list of chapters to enqueue.
     * @param autoStart whether to start the downloader after enqueing the chapters.
     */
    suspend fun downloadChapters(manga: Manga, chapters: List<Chapter>, autoStart: Boolean = true) {
        if (downloader.queueChapters(manga, chapters, autoStart)) {
            startDownloads()
        }
    }

    /**
     * Tells the downloader to enqueue the given list of downloads at the start of the queue.
     *
     * @param downloads the list of downloads to enqueue.
     */
    suspend fun addDownloadsToStartOfQueue(downloads: List<Download>) {
        if (downloads.isEmpty()) return
        downloader.updateQueue { queue ->
            val chapterIds = downloads.mapTo(HashSet()) { it.chapter.id }
            downloads + queue.filter { it.chapter.id !in chapterIds }
        }
        startDownloads()
    }

    /**
     * Builds the page list of a downloaded chapter.
     *
     * @param source the source of the chapter.
     * @param manga the manga of the chapter.
     * @param chapter the downloaded chapter.
     * @return the list of pages from the chapter.
     */
    suspend fun buildPageList(source: Source, manga: Manga, chapter: Chapter): List<Page> {
        val chapterDir = provider.findChapterDir(chapter.name, chapter.scanlator, chapter.url, manga.title, source)
        val files = withIOContext {
            chapterDir?.listFiles().orEmpty()
                .filter { it.isFile && ImageUtil.isImage(it.name) { it.openInputStream() } }
        }

        if (files.isEmpty()) {
            throw Exception(context.stringResource(MR.strings.page_list_empty_error))
        }

        return files.sortedBy { it.name }
            .mapIndexed { i, file ->
                Page(i, uri = file.uri).apply { status = Page.State.Ready }
            }
    }

    /**
     * Returns the ids of the downloaded chapters among the given chapters of the manga.
     *
     * @param chapters the chapters to query, all of [manga].
     * @param manga the manga of the chapters.
     */
    fun getDownloadedChapterIds(chapters: List<Chapter>, manga: Manga): Set<Long> {
        return cache.getDownloadedChapterIds(chapters, manga.title, manga.source)
    }

    /**
     * Returns true if the chapter is downloaded.
     *
     * @param chapterName the name of the chapter to query.
     * @param chapterScanlator scanlator of the chapter to query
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
        return cache.isChapterDownloaded(chapterName, chapterScanlator, chapterUrl, mangaTitle, sourceId)
    }

    /**
     * Returns true if the chapter is present on disk, bypassing the directory cache.
     *
     * @param chapterName the name of the chapter to query.
     * @param chapterScanlator scanlator of the chapter to query
     * @param mangaTitle the title of the manga to query.
     * @param source the source of the chapter.
     */
    suspend fun isChapterDownloadedOnDisk(
        chapterName: String,
        chapterScanlator: String?,
        chapterUrl: String,
        mangaTitle: String,
        source: Source,
    ): Boolean {
        return provider.findChapterDir(chapterName, chapterScanlator, chapterUrl, mangaTitle, source) != null
    }

    // RK: the entry's download directory, for the details overflow's Open folder. Null until
    //     something is downloaded.
    suspend fun findMangaDir(manga: Manga, source: Source) = provider.findMangaDir(manga.title, source)

    /**
     * Returns the amount of downloaded chapters.
     */
    fun getDownloadCount(): Int {
        return cache.getTotalDownloadCount()
    }

    /**
     * Returns the amount of downloaded chapters for a manga.
     *
     * @param manga the manga to check.
     */
    fun getDownloadCount(manga: Manga): Int {
        return cache.getDownloadCount(manga)
    }

    /**
     * Returns the amount of downloaded chapters for each of the given manga, keyed by manga id.
     *
     * @param manga the manga to check.
     */
    fun getDownloadCounts(manga: List<Manga>): Map<Long, Int> {
        return cache.getDownloadCounts(manga)
    }

    suspend fun cancelQueuedDownloads(downloads: List<Download>) {
        removeFromDownloadQueue(downloads.map { it.chapter }) // RK: the rule below, which empties a paused queue
    }

    /**
     * Deletes the directories of a list of downloaded chapters.
     *
     * @param chapters the list of chapters to delete.
     * @param manga the manga of the chapters.
     * @param source the source of the chapters.
     */
    suspend fun deleteChapters(chapters: List<Chapter>, manga: Manga, source: Source) {
        withIOContext {
            // RK --> a Delete the user asked for is not held back by the categories kept from removal,
            // which govern automatic removal only (deleteRemovableChapters); upstream filters both alike
            val filteredChapters = deletableDownloads(
                chapters,
                allowBookmarked = downloadPreferences.removeBookmarkedChapters.get(),
                isBookmarked = Chapter::bookmark,
            )
            // RK <--
            if (filteredChapters.isEmpty()) {
                return@withIOContext
            }

            removeFromDownloadQueue(filteredChapters) // RK: upstream's dequeue, plus the rule below

            val (mangaDir, chapterDirs) = provider.findChapterDirs(filteredChapters, manga, source)
            chapterDirs.forEach { it.delete() }
            cache.removeChapters(filteredChapters, manga)

            // Delete manga directory if empty
            // RK: by a trusted listing, since a picked folder's failed listing reads as empty too, as novels' does
            if (mangaDir?.listOrNull(context)?.isEmpty() == true) {
                deleteManga(manga, source, removeQueued = false)
            }
        }
    }

    // RK --> automatic removal, which leaves what the categories kept from removal protect;
    // deleteChapters is the manual delete and does not ask them. The reader's pending delete filtered
    // when it queued (enqueueChaptersToDelete), and its saved rows carry no read state to ask again
    suspend fun deleteRemovableChapters(chapters: List<Chapter>, manga: Manga, source: Source) {
        deleteChapters(getChaptersToDelete(chapters, manga), manga, source)
    }
    // RK <--

    /**
     * Deletes the directory of a downloaded manga.
     *
     * @param manga the manga to delete.
     * @param source the source of the manga.
     * @param removeQueued whether to also remove queued downloads.
     */
    suspend fun deleteManga(manga: Manga, source: Source, removeQueued: Boolean = true) {
        withIOContext {
            if (removeQueued) {
                removeQueuedManga(manga) // RK
            }
            // RK --> a folder another manga on the source is named onto holds its downloads too, so only this
            // manga's chapters go, and the folder only once that leaves it empty, as renameManga leaves it in place
            val mangaDir = provider.findMangaDir(manga.title, source)
            if (mangaDir != null && folderIsShared(manga, mangaDir.name.orEmpty())) {
                val chapters = getChaptersByMangaId.await(manga.id)
                provider.findChapterDirs(chapters, manga, source).second.forEach { it.delete() }
                cache.removeChapters(chapters, manga)
                if (mangaDir.listOrNull(context)?.isEmpty() != true) return@withIOContext
            }
            // RK <--
            provider.findMangaDir(manga.title, source)?.delete()
            cache.removeManga(manga)

            // Delete source directory if empty
            // RK: only once a trusted listing shows it empty, as novels' deleteNovel does
            if (provider.findSourceDir(source)?.deleteIfEmpty(context) == true) {
                cache.removeSource(source)
            }
        }
    }

    // RK --> upstream's dequeue, then a paused queue emptied one series at a time has nothing left to
    // resume, so clear and stop: DownloadWorker waits out a network pause until stop() clears it
    private suspend fun removeFromDownloadQueue(chapters: List<Chapter>) {
        val wasRunning = downloader.isRunning
        // dequeue waits for the saved queue to land, so the empty check below cannot wipe it from storage
        downloader.dequeue(chapters)
        if (!wasRunning && queueState.value.isEmpty()) clearQueue()
    }

    private suspend fun folderIsShared(manga: Manga, folder: String): Boolean =
        sharesDownloadFolder(folder, otherFolderNames(manga))

    // Every other manga named into the manga's source folder, which a source of the same name and language shares
    private suspend fun otherFolderNames(manga: Manga): List<String> {
        val folder = provider.getSourceDirName(sourceManager.getOrStub(manga.source))
        val sharing = (sourceManager.getAll() + sourceManager.getStubSources())
            .filter { provider.getSourceDirName(it).equals(folder, ignoreCase = true) }
            .mapTo(hashSetOf(manga.source)) { it.id }
        return sourceTitles.otherMangaTitles(sharing, manga.id).map(provider::getMangaDirName)
    }

    // A whole manga leaves the queue by the rule above, so emptying a paused queue ends it too
    private suspend fun removeQueuedManga(manga: Manga) {
        downloader.awaitQueueRestored() // before the saved queue lands the series' chapters are not in it
        val queued = queueState.value.filter { it.manga.id == manga.id }.map { it.chapter }
        if (queued.isNotEmpty()) removeFromDownloadQueue(queued)
    }
    // RK <--

    /**
     * Adds a list of chapters to be deleted later.
     *
     * @param chapters the list of chapters to delete.
     * @param manga the manga of the chapters.
     */
    suspend fun enqueueChaptersToDelete(chapters: List<Chapter>, manga: Manga) {
        pendingDeleter.addChapters(getChaptersToDelete(chapters, manga), manga)
    }

    /**
     * Triggers the execution of the deletion of pending chapters.
     */
    suspend fun deletePendingChapters() {
        val pendingChapters = pendingDeleter.getPendingChapters()
        for ((manga, chapters) in pendingChapters) {
            // RK: the stub names the same folder; skipping an uninstalled source lost its chapters, read clears them
            val source = sourceManager.getOrStub(manga.source)
            deleteChapters(chapters, manga, source)
        }
    }

    /**
     * Renames source download folder
     *
     * @param oldSource the old source.
     * @param newSource the new source.
     */
    // RK: false while the move is not done (a folder it cannot read, titles left to move, a failed rename), so the
    //     caller keeps the old name on record and the next launch tries again
    suspend fun renameSource(oldSource: Source, newSource: Source): Boolean = withIOContext {
        // RK --> read from a trusted listing, since a picked folder answers a failed lookup as no folder to move
        val root = provider.downloadsDir ?: return@withIOContext false
        val listed = root.listOrNull(context) ?: return@withIOContext false
        val oldFolder = listed.folderRecovering(provider.getSourceDirName(oldSource))?.takeIf { it.isDirectory }
            ?: return@withIOContext true
        // RK <--
        val newName = provider.getSourceDirName(newSource)

        if (oldFolder.name == newName) return@withIOContext true // RK

        // RK --> a folder another source of the same name and language still reads keeps it: this source's titles move
        // Every recorded name, installed sources' too: getStubSources leaves those out, so a source renamed in the
        // same pass would read as gone from the folder it still shares
        val shared = (sourceManager.getAll() + stubSources.subscribeAll().first()).any {
            it.id != newSource.id && provider.getSourceDirName(it).equals(oldFolder.name, ignoreCase = true)
        }
        if (shared) {
            val titles = sourceTitles.otherMangaTitles(listOf(newSource.id), NO_MANGA).map(provider::getMangaDirName)
            return@withIOContext DownloadFolderMerge.moveTitles(
                context,
                root,
                from = oldFolder,
                target = newName,
                titles = titles,
            )
        }
        // RK <--

        // RK --> the shared rename, judged by the name it produced, as the novel source folders' is. A failed one
        // stays unrecorded, where upstream records it and leaves the downloads under a name nothing reads. A new name
        // another folder holds leaves this one where it is, recorded, or the same dodged rename fails every launch
        if (!movesDownloadFolder(oldFolder, newName, emptyList())) return@withIOContext true
        if (!oldFolder.rename(newName)) {
            logcat(LogPriority.ERROR) { "Failed to rename source download folder: ${oldFolder.name}" }
            return@withIOContext false
        }
        true
        // RK <--
    }

    /**
     * Renames manga download folder
     *
     * @param manga the manga
     * @param newTitle the new manga title.
     */
    suspend fun renameManga(manga: Manga, newTitle: String) = withIOContext {
        val source = sourceManager.getOrStub(manga.source)
        val oldFolder = provider.findMangaDir(manga.title, source) ?: return@withIOContext
        val newName = provider.getMangaDirName(newTitle)

        if (oldFolder.name == newName) return@withIOContext
        // RK --> a folder another manga on the source shares, or a name another folder holds, stays put
        val otherFolders = otherFolderNames(manga)
        if (!movesDownloadFolder(oldFolder, newName, otherFolders)) return@withIOContext
        // RK <--

        // just to be safe, don't allow downloads for this manga while renaming it
        removeQueuedManga(manga) // RK

        // RK: the shared rename, judged by the name it produced, as renameNovel's is (TitleRenameFolderConformanceTest)
        if (oldFolder.rename(newName)) {
            cache.renameManga(manga, oldFolder, newTitle)
        } else {
            logcat(LogPriority.ERROR) { "Failed to rename manga download folder: ${oldFolder.name}" }
        }
    }

    /**
     * Renames an already downloaded chapter
     *
     * @param source the source of the manga.
     * @param manga the manga of the chapter.
     * @param oldChapter the existing chapter with the old name.
     * @param newChapter the target chapter with the new name.
     */
    suspend fun renameChapter(source: Source, manga: Manga, oldChapter: Chapter, newChapter: Chapter) =
        withIOContext {
            val oldNames = provider.getValidChapterDirNames(oldChapter.name, oldChapter.scanlator, oldChapter.url)
            val mangaDir = provider.getMangaDir(manga.title, source).getOrElse { e ->
                logcat(LogPriority.ERROR, e) {
                    "Manga download folder doesn't exist. Skipping renaming after source sync"
                }
                return@withIOContext
            }

            // Assume there's only 1 version of the chapter name formats present
            val oldDownload = oldNames.asSequence()
                .mapNotNull { mangaDir.findFile(it) }
                .firstOrNull() ?: return@withIOContext

            var newName = provider.getChapterDirName(newChapter.name, newChapter.scanlator, newChapter.url)
            if (oldDownload.isFile && oldDownload.extension == "cbz") {
                newName += ".cbz"
            }

            if (oldDownload.name == newName) return@withIOContext

            // RK: judged by the name it produced, as the novel rename-on-sync is (RenameOnSyncConformanceTest)
            if (oldDownload.rename(newName)) {
                cache.removeChapter(oldChapter, manga)
                cache.addChapter(newName, mangaDir, manga)
            } else {
                logcat(LogPriority.ERROR) { "Could not rename downloaded chapter: ${oldNames.joinToString()}" }
            }
        }

    private suspend fun getChaptersToDelete(chapters: List<Chapter>, manga: Manga): List<Chapter> {
        // RK: through the removal filter novels share, so both types keep the same chapters
        return removableDownloads(
            chapters,
            excluded = downloadPreferences.removeExcludeCategories.get(),
            allowBookmarked = downloadPreferences.removeBookmarkedChapters.get(),
            isRead = Chapter::read,
            isBookmarked = Chapter::bookmark,
        ) { getCategories.await(manga.id).map { it.id } }
    }

    fun statusFlow(): Flow<Download> = queueState
        .flatMapLatest { downloads ->
            downloads
                .map { download ->
                    download.statusFlow.drop(1).map { download }
                }
                .merge()
        }
        .onStart {
            emitAll(
                queueState.value.filter { download -> download.status == Download.State.DOWNLOADING }.asFlow(),
            )
        }

    fun progressFlow(): Flow<Download> = queueState
        .flatMapLatest { downloads ->
            downloads
                .map { download ->
                    download.progressFlow.drop(1).map { download }
                }
                .merge()
        }
        .onStart {
            emitAll(
                queueState.value.filter { download -> download.status == Download.State.DOWNLOADING }
                    .asFlow(),
            )
        }
}

// RK: no manga row has this id, so otherMangaTitles answers every title of the sources it is given
private const val NO_MANGA = -1L
