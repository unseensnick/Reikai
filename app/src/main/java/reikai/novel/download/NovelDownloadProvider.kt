package reikai.novel.download

import android.content.Context
import com.hippo.unifile.UniFile
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.data.download.DownloadProvider
import eu.kanade.tachiyomi.util.storage.DiskUtil
import logcat.LogPriority
import reikai.domain.download.chapterFileLookup
import reikai.domain.novel.NovelPreferences
import reikai.domain.novel.model.Novel
import reikai.domain.novel.model.NovelChapter
import reikai.novel.source.isNovelAppSourceId
import reikai.storage.deleteFile
import reikai.storage.deleteIfEmpty
import reikai.storage.deleteTree
import reikai.storage.findFolderRecovering
import reikai.storage.findOrMakeFolder
import reikai.storage.listOrNull
import reikai.storage.recoverInFlightRenames
import reikai.storage.recoverSetAside
import reikai.storage.rename
import reikai.storage.replace
import reikai.storage.setAsideBase
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.storage.service.StorageManager
import java.util.Locale

/**
 * Resolves on-disk locations for downloaded novel chapter text, mirroring the manga [DownloadProvider]:
 * `<novel downloads dir>/<source>/<novel title>/<chapter name>[_<url hash>].html`, the chapter part named by
 * manga's rule, hash setting included. Derived from stable metadata rather than numeric DB ids, so a download
 * survives reinstall, restore and storage moves. The `<source>` folder is found by the source's id
 * ([sourceFoldersById]) and named once, when it is made ([sourceDirName]); a source renamed later keeps it.
 * One self-contained HTML file per chapter, written to a temp name and renamed on success.
 */
@Inject
@SingleIn(AppScope::class)
class NovelDownloadProvider(
    private val context: Context,
    private val storageManager: StorageManager,
    private val downloadProvider: DownloadProvider,
    private val libraryPreferences: LibraryPreferences,
    private val novelPreferences: NovelPreferences,
) {

    // Read fresh, as Mihon's DownloadProvider reads its root, so a storage change reaches every caller at once
    private val downloadsDir: UniFile?
        get() = storageManager.getNovelDownloadsDirectory()

    // Name derivation. The string overloads are the real API (so callers with denormalized rows, e.g.
    // the Updates screen, don't need to rebuild a Novel); the typed overloads are thin shims. Source is
    // novel-specific (plugin id); title + chapter reuse the manga provider so both content types produce
    // byte-identical folder/file names for the same inputs.

    /** The id [source]'s folder is found by, whatever name follows it: see [sourceFoldersById]. */
    fun sourceFolderKey(source: String): String = folderName(source)

    /**
     * The name a new folder for [source] takes: its id, then its name as the seen record holds it now, an app
     * catalogue's with its language (`tachiyomi_123 [Novel Site EN]`, `plugin [Plugin Site]`). The bare id when no
     * name is recorded. The name goes in brackets, which file names keep under either non-ASCII setting, so preview
     * builds' `Name (LANG)` and `id (Name)` folders read as no source's, but for the residue downloads.md records.
     */
    fun sourceDirName(source: String): String {
        val key = sourceFolderKey(source)
        val identity = novelPreferences.seenNovelSources().get()[source]
        val name = identity?.name?.takeIf { it.isNotBlank() && it != source } ?: return key
        val lang = identity.lang?.takeIf { isNovelAppSourceId(source) && it.isNotBlank() }?.uppercase(Locale.ROOT)
        return folderName(if (lang != null) "$key [$name $lang]" else "$key [$name]")
    }

    /** [label] made a valid file name under the current non-ASCII setting. */
    private fun folderName(label: String): String =
        DiskUtil.buildValidFilename(label, disallowNonAscii = libraryPreferences.disallowNonAsciiFilenames.get())

    fun novelDirName(title: String): String = downloadProvider.getMangaDirName(title)

    /** The on-disk file name a chapter's download is written to: `<manga-style chapter dir name>.html`. */
    fun chapterFileName(
        chapterName: String,
        chapterUrl: String,
        enableChapterNameHash: Boolean = libraryPreferences.enableChapterNameHash.get(),
    ): String = downloadProvider.getChapterDirName(
        chapterName,
        null,
        chapterUrl,
        enableChapterNameHash = enableChapterNameHash,
    ) + HTML_EXT

    /**
     * File names a chapter's download might sit under, current first: the manga provider's names for it under
     * every file-name setting, so changing one doesn't orphan a download. No `.cbz`: novels are text-only.
     */
    fun validChapterFileNames(chapterName: String, chapterUrl: String): List<String> =
        downloadProvider.getChapterNameVariants(chapterName, null, chapterUrl).map { it + HTML_EXT }

    fun novelDirName(novel: Novel): String = novelDirName(novel.title)
    fun chapterFileName(chapter: NovelChapter): String = chapterFileName(chapter.name, chapter.url)
    fun validChapterFileNames(chapter: NovelChapter): List<String> =
        validChapterFileNames(chapter.name, chapter.url)

    // The root's source folders by id, kept until the root changes or a folder is made or deleted here, since a
    // listing is two queries on a picked folder and a chapter read or write asks for it each time
    @Volatile
    private var folderMap: Pair<String, Map<String, UniFile>>? = null

    // Bumped by every drop, so a listing taken before one is never stored after it; both under mapLock
    private var folderMapGeneration = 0
    private val mapLock = Any()

    /** Forgets the source folders read, for the download index's rescan, which may follow a change made elsewhere. */
    fun dropFolderMap() = synchronized(mapLock) {
        folderMapGeneration++
        folderMap = null
    }

    /**
     * The source folders of [root] from a trusted listing, since a picked folder's failed listing reads as no folder
     * and a write would make a second one beside it. Null when the listing cannot be trusted.
     */
    private fun sourceFolders(root: UniFile): Map<String, UniFile>? {
        val rootKey = root.uri.toString()
        folderMap?.takeIf { it.first == rootKey }?.let { return it.second }
        val generation = synchronized(mapLock) { folderMapGeneration }
        val listed = root.listOrNull(context) ?: return null
        val folders = sourceFoldersById(recoverInFlightRenames(listed))
        synchronized(mapLock) { if (folderMapGeneration == generation) folderMap = rootKey to folders }
        return folders
    }

    private fun findSourceDir(root: UniFile, source: String): UniFile? =
        sourceFolders(root)?.get(sourceFolderKey(source))

    // Held while a folder is found or made, so a page save and a download making one at once never make "X (1)"
    private val folderLock = Any()

    /**
     * The novel's series folder, found or made with its source folder under the one lock every folder made here
     * takes. Null when the root's listing cannot be trusted, so a source never gets a second folder.
     */
    private fun novelDir(novel: Novel): UniFile? = synchronized(folderLock) {
        val root = downloadsDir ?: return null
        // A miss, or a folder that makes nothing, may be a map gone stale since it was read (a folder made or
        // deleted outside the app), so the root is read once more before a source folder is made
        repeat(2) { attempt ->
            val known = (sourceFolders(root) ?: return null)[sourceFolderKey(novel.source)]
            if (known == null && attempt == 0) {
                dropFolderMap()
                return@repeat
            }
            val sourceDir =
                known ?: root.findOrMakeFolder(context, sourceDirName(novel.source)).also { dropFolderMap() }
            sourceDir?.findOrMakeFolder(context, novelDirName(novel))?.let { return it }
            dropFolderMap()
        }
        null
    }

    /** The novel's download directory, or null when nothing has been downloaded yet. */
    fun findNovelDir(novel: Novel): UniFile? =
        downloadsDir?.let { findSourceDir(it, novel.source) }?.findFolderRecovering(novelDirName(novel))

    fun findChapterFile(novel: Novel, chapter: NovelChapter): UniFile? {
        val dir = findNovelDir(novel) ?: return null
        return validChapterFileNames(chapter).firstNotNullOfOrNull { dir.findFile(it) }
    }

    fun readChapter(novel: Novel, chapter: NovelChapter): String? =
        (findChapterFile(novel, chapter) ?: recoveredChapterFile(novel, chapter))?.let(::readChapter)

    internal fun readChapter(file: UniFile): String? =
        file.takeIf { it.exists() }?.openInputStream()?.bufferedReader()?.use { it.readText() }

    // A chapter the index lists that a write killed between its two renames left set aside, put back; asked only on a
    // read, since a lookup for a chapter not downloaded yet would list the folder each time
    private fun recoveredChapterFile(novel: Novel, chapter: NovelChapter): UniFile? {
        val listed = recoveredFiles(findNovelDir(novel) ?: return null)
        return validChapterFileNames(chapter).firstNotNullOfOrNull { name -> listed.firstOrNull { it.name == name } }
    }

    /**
     * Persist a chapter's HTML, creating parent dirs, through [replace]: written beside the earlier file and
     * swapped in once whole, so a scan never sees a partial file and a failed write or rename keeps the earlier
     * one. False when no storage dir is configured or the file could not take its name.
     */
    fun writeChapter(
        novel: Novel,
        chapter: NovelChapter,
        html: String,
        finalName: String = chapterFileName(chapter),
    ): Boolean = synchronized(folderLock) {
        // Under the folder lock, so a delete of a folder found empty can never land between making it and the write
        val dir = novelDir(novel) ?: return false
        runCatching {
            dir.replace(context, finalName) { it.bufferedWriter().use { writer -> writer.write(html) } }
        }
            .onFailure { logcat(LogPriority.WARN, it) { "Could not write a chapter of novel ${novel.id}" } }
            .isSuccess
    }

    /**
     * [novelDir]'s files, with a chapter a [writeChapter] or a letter-case rename killed between its two renames put back, under the lock that write takes, so a recovery never meets a write halfway through its swap.
     */
    fun recoveredFiles(novelDir: UniFile): List<UniFile> = synchronized(folderLock) {
        recoverSetAside(recoverInFlightRenames(novelDir.listFiles().orEmpty().toList()))
    }

    /** Deletes [chapters]' files, all [novel]'s, each the first of its names found, as Mihon's findChapterDirs picks. */
    fun deleteChapters(novel: Novel, chapters: List<NovelChapter>) {
        val folder = findNovelDir(novel) ?: return
        val find = folder.chapterFileLookup(chapters.size)
        chapters.forEach { chapter -> val _ = validChapterFileNames(chapter).firstNotNullOfOrNull(find)?.deleteFile() }
        // And what a write killed part way set aside, which the next scan would put back under the name just freed
        val names = chapters.flatMapTo(HashSet()) { chapter -> validChapterFileNames(chapter).map(String::lowercase) }
        folder.listFiles().orEmpty().forEach { file ->
            val base = file.name?.let(::setAsideBase)?.lowercase()
            if (base in names) {
                val _ = file.deleteFile()
            }
        }
    }

    /** Deletes [folder], the novel's as the caller found and checked it, then its source's folder once a trusted listing shows it empty, as manga's does. */
    fun deleteNovel(novel: Novel, folder: UniFile?) {
        val _ = folder?.deleteTree()
        deleteSourceDirIfEmpty(novel.source)
    }

    /**
     * Deletes the novel's folder, as [deleteNovel], when [deleteIfEmpty] finds nothing left in it, checked and
     * deleted under the folder lock so a chapter written meanwhile keeps it. True when it went.
     */
    fun deleteNovelIfEmpty(novel: Novel): Boolean = synchronized(folderLock) {
        if (findNovelDir(novel)?.deleteIfEmpty(context) != true) return false
        deleteSourceDirIfEmpty(novel.source)
        true
    }

    // Under the folder lock: a picked folder's delete takes everything in it, so a write must not land between
    private fun deleteSourceDirIfEmpty(source: String) = synchronized(folderLock) {
        if (downloadsDir?.let { findSourceDir(it, source) }?.deleteIfEmpty(context) == true) dropFolderMap()
    }

    /**
     * Moves the novel's folder to [newTitle]'s name by [rename]. False when there was nothing to move or the move
     * failed.
     */
    fun renameNovel(novel: Novel, newTitle: String): Boolean {
        val dir = findNovelDir(novel) ?: return false
        val newName = novelDirName(newTitle)
        if (dir.name == newName) return false
        return dir.rename(newName)
    }

    /** Free bytes on the volume novel downloads go to, or -1 when it cannot be read. */
    fun availableSpace(): Long = downloadsDir?.let(DiskUtil::getAvailableStorageSpace) ?: -1L

    /**
     * Rename a downloaded chapter's file when its title changes, so the stable-name path follows the new
     * title (mirrors the manga [eu.kanade.tachiyomi.data.download.DownloadManager] rename-on-sync, pinned by
     * RenameOnSyncConformanceTest, and named by the manga provider's getChapterDirName on both sides).
     * No-op when nothing is downloaded or the name is unchanged; returns true only when a file was
     * actually renamed.
     */
    fun renameChapter(novel: Novel, oldChapter: NovelChapter, newChapter: NovelChapter): Boolean {
        val oldFile = findChapterFile(novel, oldChapter) ?: return false
        val newName = chapterFileName(newChapter)
        if (oldFile.name == newName) return false
        return oldFile.rename(newName)
    }

    companion object {
        private const val HTML_EXT = ".html"
    }
}

/**
 * Each source's download folder in [listed], the novel download root's listing, keyed by the source id it is named
 * by ([NovelDownloadProvider.sourceFolderKey]): the bare id, as 0.5.1 named it, or the id followed by " [" and a
 * name. The key ends at the first " [", so `tachiyomi_12` never reads `tachiyomi_123 [Novel Site]`, and an id holding
 * " [" itself would never be found (no plugin or app id does). Where one id has two folders the bare one wins, then
 * the first by name, so every reader picks the same one. Only a known file is left out: a folder whose own query
 * fails answers false to isDirectory too, and leaving it out would make a second folder for its source.
 */
internal fun sourceFoldersById(listed: List<UniFile>): Map<String, UniFile> =
    listed.filter { !it.isFile && !it.name.isNullOrBlank() }
        .sortedBy { it.name }
        .groupBy { it.name!!.substringBefore(" [") }
        .mapValues { (_, folders) -> folders.first() }
