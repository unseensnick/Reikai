package eu.kanade.tachiyomi.data.download

import android.content.Context
import com.hippo.unifile.UniFile // RK
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.data.download.model.Download
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.online.HttpSource
import eu.kanade.tachiyomi.ui.reader.model.ReaderChapter // RK
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.withContext
import logcat.LogPriority
import reikai.domain.download.ChapterFileGuard // RK
import reikai.domain.download.DownloadProtection // RK
import reikai.domain.download.deletableDownloads // RK
import reikai.domain.download.downloadOwner // RK
import reikai.domain.download.downloadRelease // RK
import reikai.domain.download.movesDownloadFolder // RK
import reikai.domain.download.readerAccess // RK
import reikai.domain.download.removableDownloads // RK
import reikai.domain.download.sharesDownloadFolder // RK
import reikai.domain.download.withChapterFiles // RK
import reikai.domain.library.StoredType // RK
import reikai.domain.source.SourceTitlesRepository // RK
import reikai.storage.PARKED_PREFIX
import reikai.storage.deleteIfEmpty // RK
import reikai.storage.deleteTree
import reikai.storage.listOrNull // RK
import reikai.storage.parkIfSpent
import reikai.storage.rename // RK
import reikai.util.inOrderOf // RK
import tachiyomi.core.common.i18n.stringResource // RK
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
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.i18n.MR // RK
import java.io.IOException // RK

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
    private val fileGuard: ChapterFileGuard, // RK
) {

    val queueState
        get() = downloader.queueState

    // RK: lets the download queue tell a queue read before the startup restore landed from one read after
    val isQueueRestored: Boolean get() = downloader.isQueueRestored

    internal fun isWriting(chapterId: Long) = downloader.isWriting(chapterId) // RK

    suspend fun awaitQueueRestored() = downloader.awaitQueueRestored()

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
     */
    // RK: the reader has already identified the exact folder it owns
    suspend fun buildPageList(chapterDir: UniFile): List<Page> {
        val files = withIOContext {
            chapterDir.listFiles().orEmpty() // RK
                .filter { it.isFile && ImageUtil.isImage(it.name) { it.openInputStream() } }
        }

        // RK: an empty folder answers no pages, as an empty archive does; ChapterLoader gives the reader the error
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

    // RK: a series renamed while a reader or a queue still holds the old row
    internal suspend fun current(manga: Manga): Manga =
        manga.copy(title = fileGuard.currentTitle(StoredType.MANGA, manga.downloadOwner()))

    // RK --> do not open a retained copy by name or refetch an unavailable address
    internal suspend fun readerAccess(manga: Manga, reader: ReaderChapter): DownloadProtection {
        val (current, access) = fileGuard.readerAccess(
            StoredType.MANGA,
            manga.downloadOwner(),
            reader.chapter,
            Chapter::downloadRelease,
            getChapter::await,
        ) ?: throw IOException(context.stringResource(MR.strings.chapter_not_found))
        if (current !== reader.chapter) {
            reader.update { it.copy(url = current.url, name = current.name, scanlator = current.scanlator) }
        }
        return access
    }

    internal suspend fun <T> withReaderFiles(manga: Manga, block: suspend () -> T): T =
        withChapterFiles(StoredType.MANGA, fileGuard.titleFolder(manga.title), block)

    private suspend fun deleteFiles(chapters: List<Chapter>, manga: Manga, source: Source): UniFile? {
        if (chapters.isEmpty()) return null
        val protection = fileGuard.inspect(
            StoredType.MANGA,
            manga.downloadOwner(),
            chapters.map {
                it.downloadRelease()
            },
        )
        // A broad lookup could select the retained name before the verified live hash.
        val selected = chapters.filter { protection.readable(it.id) }.mapNotNull { protection.copies[it.id] }
        selected.forEach { it.delete() }
        if (selected.isNotEmpty()) cache.invalidateCache()
        val safe = chapters.filterNot { protection.blocked(it.id) || it.id in protection.needsListing }
        if (safe.isEmpty()) return selected.firstOrNull()?.parentFile
        val (dir, files) = provider.findChapterDirs(safe, manga, source)
        files.forEach { it.delete() }
        cache.removeChapters(safe, manga)
        return dir
    }
    // RK <--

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

            // RK --> recheck after dequeue, under the same lock as retention and recovery
            withChapterFiles(StoredType.MANGA, fileGuard.titleFolder(manga.title)) {
                val mangaDir = deleteFiles(filteredChapters, manga, source)
                if (mangaDir != null && (mangaDir.deleteIfEmpty(context) || parkSpentTitle(mangaDir, manga))) {
                    cache.removeManga(manga)
                    if (provider.deleteSourceDirIfEmpty(source)) cache.removeSource(source)
                }
            }
            // RK <--
        }
    }

    // RK --> automatic removal, which leaves what the categories kept from removal protect;
    // deleteChapters is the manual delete and does not ask them
    suspend fun deleteRemovableChapters(chapters: List<Chapter>, manga: Manga, source: Source) {
        deleteChapters(getChaptersToDelete(chapters, manga), manga, source)
    }

    // An unverified leftover can outlive a retry. Free the title name without discarding its contents.
    private suspend fun parkSpentTitle(folder: UniFile, manga: Manga): Boolean {
        val left = folder.listOrNull(context) ?: return false
        if (left.none { it.isDirectory && it.name.orEmpty().startsWith(PARKED_PREFIX) } ||
            folderIsShared(manga, folder.name.orEmpty()) ||
            fileGuard.protectedFolder(StoredType.MANGA, manga.downloadOwner())
        ) {
            return false
        }
        return folder.parkIfSpent(context)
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
            // RK --> a shared folder or a retained download must survive a title-wide delete
            withChapterFiles(StoredType.MANGA, fileGuard.titleFolder(manga.title)) {
                val mangaDir = provider.findMangaDir(manga.title, source)
                val isShared = mangaDir != null && folderIsShared(manga, mangaDir.name.orEmpty())
                if (mangaDir != null &&
                    (isShared || fileGuard.protectedFolder(StoredType.MANGA, manga.downloadOwner()))
                ) {
                    deleteFiles(getChaptersByMangaId.await(manga.id), manga, source)
                    if (!isShared) {
                        val left = mangaDir.listOrNull(context).orEmpty()
                        val spare = fileGuard.unclaimed(StoredType.MANGA, manga.downloadOwner(), left)
                        spare.forEach { val _ = it.deleteTree() }
                        if (spare.isNotEmpty()) cache.invalidateCache()
                    }
                    if (mangaDir.listOrNull(context)?.isEmpty() != true) return@withChapterFiles
                }
                mangaDir?.delete()
                cache.removeManga(manga)
                if (provider.deleteSourceDirIfEmpty(source)) cache.removeSource(source)
            }
            // RK <--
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
            // RK --> the rows as stored now, as the novel reader's: since they were queued one may have been
            // bookmarked, marked unread or never saved as read, and only a read one was ever meant to go
            val read = chapters.mapNotNull { queued ->
                getChapter.await(queued.id)?.takeIf { it.read && it.mangaId == manga.id && it.url == queued.url }
            }
            // The stub names the same folder; skipping an uninstalled source lost its chapters, read clears them
            val source = sourceManager.getOrStub(manga.source)
            deleteRemovableChapters(read, manga, source)
            // RK <--
        }
    }

    // RK --> Keep using the recorded folder if a claim or a shared source prevents its move.
    internal fun useSourceFolder(source: Source) = provider.useSourceFolder(source)

    suspend fun renameSource(oldSource: Source, newSource: Source): Boolean = withIOContext {
        withChapterFiles(StoredType.MANGA) {
            provider.moveSourceFolder(oldSource, newSource) { before, after ->
                !fileGuard.protectedMangaSource(oldSource.id, before) &&
                    !fileGuard.protectedMangaSource(newSource.id, after) &&
                    (sourceManager.getAll() + sourceManager.getStubSources()).none {
                        it.id != oldSource.id && provider.getSourceDirName(it).equals(before, true)
                    }
            }.also { moved -> if (moved) cache.invalidateCache() }
        }
    }
    // RK <--

    // RK --> Check the folder under the recovery lock before changing the title or dropping queued chapters.
    // Null defers the title only. A failed database write must not move the folder.
    @IgnorableReturnValue
    suspend fun renameManga(manga: Manga, newTitle: String, commit: suspend () -> Boolean = { true }): Boolean? =
        withIOContext {
            withChapterFiles(StoredType.MANGA) {
                val owner = manga.downloadOwner()
                if (fileGuard.blocksTitleMove(StoredType.MANGA, owner, newTitle)) {
                    return@withChapterFiles null
                }
                // Whole once begun: the title stored without its folder leaves every download under the old name
                withContext(NonCancellable) {
                    if (!commit()) return@withContext false
                    moveMangaFolder(manga, newTitle)
                    true
                }
            }
        }

    private suspend fun moveMangaFolder(manga: Manga, newTitle: String) {
        val source = sourceManager.getOrStub(manga.source)
        val oldFolder = provider.findMangaDir(manga.title, source) ?: return
        val newName = provider.getMangaDirName(newTitle)
        if (oldFolder.name == newName) return
        if (!movesDownloadFolder(oldFolder, newName, otherFolderNames(manga))) return
        removeQueuedManga(manga)
        if (oldFolder.rename(newName)) {
            cache.renameManga(manga, oldFolder, newTitle)
        } else {
            logcat(LogPriority.ERROR) { "Failed to rename manga download folder: ${oldFolder.name}" }
        }
    }
    // RK <--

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
            // RK --> Sync committed the new name. The old name may already belong to a retained release.
            withChapterFiles(StoredType.MANGA, fileGuard.titleFolder(manga.title)) {
                val owner = manga.downloadOwner()
                val before = oldChapter.downloadRelease()
                val after = newChapter.downloadRelease()
                if (before.url != after.url || before.id != after.id) return@withChapterFiles
                val previous = fileGuard.inspect(StoredType.MANGA, owner, listOf(before))
                val next = fileGuard.inspect(StoredType.MANGA, owner, listOf(after))
                if (!next.writable(after.id) || before.id in previous.occupied) return@withChapterFiles
                val mangaDir = provider.findMangaDir(manga.title, source) ?: return@withChapterFiles
                val oldNames = provider.getValidChapterDirNames(oldChapter.name, oldChapter.scanlator, oldChapter.url)
                val oldDownload = oldNames.firstNotNullOfOrNull { mangaDir.findFile(it) } ?: return@withChapterFiles
                var newName = provider.getChapterDirName(newChapter.name, newChapter.scanlator, newChapter.url)
                if (before.id in previous.needsListing || after.id in next.needsListing) {
                    if (next.renameShared(context, before.id, previous, oldDownload, newName)) cache.invalidateCache()
                    return@withChapterFiles
                }
                if (after.id in next.occupied) return@withChapterFiles
                if (oldDownload.isFile && oldDownload.extension == "cbz") newName += ".cbz"
                if (oldDownload.name == newName) return@withChapterFiles
                // RK: judged by the name it produced, as the novel rename-on-sync is (RenameOnSyncConformanceTest)
                if (oldDownload.rename(newName)) {
                    cache.removeChapter(oldChapter, manga)
                    cache.addChapter(newName, mangaDir, manga)
                } else {
                    logcat(LogPriority.ERROR) { "Could not rename downloaded chapter: ${oldNames.joinToString()}" }
                }
            }
            // RK <--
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
