package reikai.novel.download

import android.content.Context
import com.hippo.unifile.UniFile
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.data.download.DownloadProvider
import eu.kanade.tachiyomi.util.storage.DiskUtil
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn
import logcat.LogPriority
import mihon.core.metro.AppCoroutineScope
import reikai.data.dedupe.DownloadFolderMerge
import reikai.domain.download.DownloadIndexRules
import reikai.domain.download.chapterFileLookup
import reikai.domain.download.movesDownloadFolder
import reikai.domain.novel.LnSourceIdentity
import reikai.domain.novel.NovelPreferences
import reikai.domain.novel.model.Novel
import reikai.domain.novel.model.NovelChapter
import reikai.domain.source.SourceTitlesRepository
import reikai.novel.source.isNovelAppSourceId
import reikai.storage.deleteFile
import reikai.storage.deleteIfEmpty
import reikai.storage.deleteTree
import reikai.storage.findFolderRecovering
import reikai.storage.folderRecovering
import reikai.storage.listOrNull
import reikai.storage.parkIfSpent
import reikai.storage.rename
import reikai.storage.replace
import reikai.util.runCatchingCancellable
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.storage.service.StorageManager

/**
 * Resolves on-disk locations for downloaded novel chapter text, mirroring the manga [DownloadProvider]:
 * `<novel downloads dir>/<source>/<novel title>/<chapter name>[_<url hash>].html`, the chapter part named by
 * manga's rule, hash setting included. Derived from stable metadata rather than numeric DB ids, so a download
 * survives reinstall, restore and storage moves. The `<source>` segment is [sourceFolderLabels], renamed with its
 * source ([sourceFolders]). One self-contained HTML file per chapter, written to a temp name and renamed on success.
 */
@Inject
@SingleIn(AppScope::class)
class NovelDownloadProvider(
    @AppCoroutineScope private val scope: CoroutineScope,
    private val context: Context,
    private val storageManager: StorageManager,
    private val downloadProvider: DownloadProvider,
    private val libraryPreferences: LibraryPreferences,
    novelPreferences: NovelPreferences,
    private val sourceTitles: SourceTitlesRepository,
) {

    // Read fresh, as Mihon's DownloadProvider reads its root, so a storage change reaches every caller at once
    private val downloadsDir: UniFile?
        get() = storageManager.getNovelDownloadsDirectory()

    // Where each source's folder is on disk, read once per change rather than per lookup, since the download
    // cache names a source for every library row. Before any label was stored it is the seen record's.
    private val appliedLabels = novelPreferences.downloadFolderLabels()

    @Volatile
    private var folderLabels = appliedLabels.takeIf { it.isSet() }?.get()
        ?: novelPreferences.seenNovelSources().get().let(::sourceFolderLabels)

    /**
     * The labels this launch started from: where the last one left each folder. Its saved download index can be built
     * under a newer label, for a source whose titles were left to move, which costs that index one rescan.
     */
    val launchLabels: Map<String, String> = folderLabels

    // Held by a rename with its label swap and by a chapter write, so a write between the two never makes a
    // folder under the old label the cache no longer reads.
    private val folderLock = Any()

    /**
     * Each source's folder label, emitted only once a source whose label changed has had its folder renamed,
     * so the download cache can rescan on it and find every download where it now is.
     */
    val sourceFolders: StateFlow<Map<String, String>> = novelPreferences.seenNovelSources().changes()
        .map(::sourceFolderLabels)
        .onEach { labels ->
            // Judged against the record, not the labels in use, so a later change this launch retries a source whose
            // titles were left to move rather than recording it moved
            val onDisk = appliedLabels.takeIf { it.isSet() }?.get() ?: folderLabels
            val renamed = labels.keys.filter { onDisk[it] != labels[it] }
            val leaving = titlesLeavingSharedFolders(renamed, onDisk, labels)
            synchronized(folderLock) {
                // A source the record holds at its bare id is one the upgrade could not merge into its taken label
                val unfinished =
                    renameSourceFolders(renamed, from = { onDisk[it] ?: it }, to = { labels.getValue(it) }, leaving) +
                        mergeSourceFolders(
                            renamed.filter {
                                onDisk[it] == it
                            },
                            from = { it },
                            to = { labels.getValue(it) },
                        )
                folderLabels = labels
                // A source whose titles are left to move keeps its old label on record, so the next launch moves them
                val applied = labels - unfinished + unfinished.mapNotNull { s -> onDisk[s]?.let { s to it } }
                if (renamed.isNotEmpty() || !appliedLabels.isSet()) appliedLabels.set(applied)
            }
        }
        .stateIn(scope, SharingStarted.Eagerly, folderLabels)

    // Name derivation. The string overloads are the real API (so callers with denormalized rows, e.g.
    // the Updates screen, don't need to rebuild a Novel); the typed overloads are thin shims. Source is
    // novel-specific (plugin id); title + chapter reuse the manga provider so both content types produce
    // byte-identical folder/file names for the same inputs.

    fun sourceDirName(source: String): String = folderName(sourceFolderLabel(source))

    /** What [source]'s folder is called before it is made a valid file name: see [sourceFolderLabels]. */
    fun sourceFolderLabel(source: String): String = folderLabels[source] ?: source

    /** [source] and every seen source whose folder is the same one, as two catalogues of one name and language are. */
    fun sourcesSharingFolder(source: String): Set<String> {
        val folder = sourceDirName(source)
        return folderLabels.keys.filterTo(hashSetOf(source)) { sourceDirName(it).equals(folder, ignoreCase = true) }
    }

    /**
     * Moves each of [sources]' folders from its bare id to its label, merging it into a folder of that name already
     * taken, as an upgrade from id-named folders needs. Under [folderLock], so a label swap cannot land between
     * reading a source's label and moving its folder there. A source left unfinished is recorded at its bare id, since
     * the migration never runs again: [sourceFolders] renames or merges it from there on a later launch.
     */
    fun moveIdFolders(sources: Collection<String>) = synchronized(folderLock) {
        val unfinished = renameSourceFolders(sources, from = { it }, to = ::sourceFolderLabel) +
            mergeSourceFolders(sources, from = { it }, to = ::sourceFolderLabel)
        if (unfinished.isNotEmpty()) {
            val record = appliedLabels.takeIf { it.isSet() }?.get() ?: folderLabels
            appliedLabels.set(record + unfinished.associateWith { it })
        }
    }

    /**
     * Moves each of [sources]' folders from the label [from] gives it to the one [to] gives it, where the old one
     * exists and the new one is free; a taken name leaves the folder where it is, its downloads unread but kept. A
     * source in [leavingShared] shares its folder with one that stays, so only its own titles move, those named.
     * Returns the sources whose move is not done yet, which keep their old label: every one when the downloads folder
     * is missing or cannot be listed, since a failed lookup reads as no folder to move, a folder whose rename failed,
     * and one in [leavingShared] whose titles are not all moved.
     */
    fun renameSourceFolders(
        sources: Collection<String>,
        from: (String) -> String,
        to: (String) -> String,
        leavingShared: Map<String, List<String>> = emptyMap(),
    ): Set<String> {
        val root = downloadsDir ?: return sources.toSet()
        val listed = root.listOrNull(context) ?: return sources.toSet()
        val unfinished = mutableSetOf<String>()
        sources.forEach { source ->
            val target = folderName(to(source))
            val folder = listed.folderRecovering(folderName(from(source)))?.takeIf { it.isDirectory } ?: return@forEach
            if (folder.name == target) return@forEach
            leavingShared[source]?.let { titles ->
                if (!DownloadFolderMerge.moveTitles(context, root, from = folder, target = target, titles = titles)) {
                    unfinished += source
                }
                return@forEach
            }
            // No other entry is named onto a source folder, so only a taken name keeps it in place
            if (!movesDownloadFolder(folder, target, emptyList())) return@forEach
            if (!folder.rename(target)) unfinished += source
        }
        return unfinished
    }

    /**
     * The folder names of each renamed source's own titles, for a source whose folder another source still reads
     * from after the rename, as two catalogues of one name and language do. Read from the database, since the
     * folder itself cannot tell whose title is whose.
     */
    private suspend fun titlesLeavingSharedFolders(
        renamed: List<String>,
        onDisk: Map<String, String>,
        labels: Map<String, String>,
    ): Map<String, List<String>> {
        fun before(source: String) = folderName(onDisk[source] ?: source)
        fun after(source: String) = folderName(labels[source] ?: source)
        return renamed.filter { source ->
            onDisk.keys.any {
                it != source && before(it).equals(before(source), true) && !after(it).equals(after(source), true)
            }
        }.associateWith { source -> sourceTitles.otherNovelTitles(listOf(source), NO_NOVEL).map(::novelDirName) }
    }

    /**
     * Merges each of [sources]' folders at [from]'s label into the folder at [to]'s, where [renameSourceFolders] left
     * it because that name was taken: two catalogues of one name and language share one folder, as manga's do. A
     * title both hold gets the chapters it lacks, and a chapter both hold stays in both. The old folder is set aside,
     * never deleted, once nothing in it is left visible. Returns the sources not merged yet: every one when the
     * downloads folder is missing or cannot be listed, and one whose folders cannot be listed or were not all merged.
     */
    fun mergeSourceFolders(sources: Collection<String>, from: (String) -> String, to: (String) -> String): Set<String> {
        val root = downloadsDir ?: return sources.toSet()
        val listed = root.listOrNull(context) ?: return sources.toSet()
        val unfinished = mutableSetOf<String>()
        sources.forEach { source ->
            val target = folderName(to(source))
            val name = folderName(from(source))
            if (name.equals(target, ignoreCase = true)) return@forEach
            val folder = listed.folderRecovering(name)?.takeIf { it.isDirectory } ?: return@forEach
            val into = listed.folderRecovering(target)?.takeIf { it.isDirectory } ?: return@forEach
            if (!DownloadFolderMerge.merge(context, from = folder, into = into).finished) unfinished += source
            // The titles both hold, which the merge above leaves; one it set aside is no title any more
            val titles = folder.listOrNull(context)
            val intoTitles = into.listOrNull(context)
            if (titles == null || intoTitles == null) {
                unfinished += source
                return@forEach
            }
            val merged = titles.filter { it.isDirectory }.map { title ->
                val titleName = title.name?.takeIf(DownloadIndexRules::isIndexed) ?: return@map false
                val twin = intoTitles.folderRecovering(titleName)?.takeIf { it.isDirectory } ?: return@map false
                val carry = DownloadFolderMerge.merge(context, from = title, into = twin)
                if (!carry.finished) unfinished += source
                carry.changed
            }
            if (merged.any { it }) folder.parkIfSpent(context)
        }
        return unfinished
    }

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

    fun sourceDirName(novel: Novel): String = sourceDirName(novel.source)
    fun novelDirName(novel: Novel): String = novelDirName(novel.title)
    fun chapterFileName(chapter: NovelChapter): String = chapterFileName(chapter.name, chapter.url)
    fun validChapterFileNames(chapter: NovelChapter): List<String> =
        validChapterFileNames(chapter.name, chapter.url)

    private fun novelDir(novel: Novel): UniFile? =
        downloadsDir?.madeFolder(sourceDirName(novel))?.madeFolder(novelDirName(novel))

    /** [name] here, made when missing; one a killed rename left in flight is taken back rather than twinned. */
    private fun UniFile.madeFolder(name: String): UniFile? = findFolderRecovering(name) ?: createDirectory(name)

    /** The novel's download directory, or null when nothing has been downloaded yet. */
    fun findNovelDir(novel: Novel): UniFile? =
        downloadsDir?.findFolderRecovering(sourceDirName(novel))?.findFolderRecovering(novelDirName(novel))

    fun findChapterFile(novel: Novel, chapter: NovelChapter): UniFile? {
        val dir = findNovelDir(novel) ?: return null
        return validChapterFileNames(chapter).firstNotNullOfOrNull { dir.findFile(it) }
    }

    fun readChapter(novel: Novel, chapter: NovelChapter): String? =
        findChapterFile(novel, chapter)?.takeIf { it.exists() }
            ?.openInputStream()?.bufferedReader()?.use { it.readText() }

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
        val dir = novelDir(novel) ?: return false
        runCatchingCancellable {
            dir.replace(context, finalName) { it.bufferedWriter().use { writer -> writer.write(html) } }
        }
            .onFailure { logcat(LogPriority.WARN, it) { "Could not write ${novel.title} / $finalName" } }
            .isSuccess
    }

    /** Deletes [chapters]' files, all [novel]'s, each the first of its names found, as Mihon's findChapterDirs picks. */
    fun deleteChapters(novel: Novel, chapters: List<NovelChapter>) {
        val find = findNovelDir(novel)?.chapterFileLookup(chapters.size) ?: return
        chapters.forEach { chapter -> validChapterFileNames(chapter).firstNotNullOfOrNull(find)?.deleteFile() }
    }

    /** Deletes the novel's folder, then its source's folder once a trusted listing shows it empty, as manga's does. */
    fun deleteNovel(novel: Novel) {
        findNovelDir(novel)?.deleteTree()
        downloadsDir?.findFile(sourceDirName(novel))?.deleteIfEmpty(context)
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

    /** Whether nothing is left in the novel's folder, by a trusted listing, since a failed one reads as empty too. */
    fun isNovelDirEmpty(novel: Novel): Boolean = findNovelDir(novel)?.listOrNull(context)?.isEmpty() == true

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

        // No novel row has this id, so otherNovelTitles answers every title of the sources it is given
        private const val NO_NOVEL = -1L
    }
}

/**
 * The folder label of every source the seen record names: an app catalogue as manga's `Source.toString()` names
 * one, `Name (LANG)`; a plugin by the id its updates keep, with its name beside it to tell the folders apart.
 */
internal fun sourceFolderLabels(seen: Map<String, LnSourceIdentity>): Map<String, String> =
    seen.mapValues { (id, identity) ->
        val name = identity.name.takeIf { it.isNotBlank() && it != id }
        when {
            isNovelAppSourceId(id) && name != null ->
                identity.lang?.takeIf { it.isNotBlank() }?.let { "$name (${it.uppercase()})" } ?: name
            name != null -> "$id ($name)"
            else -> id
        }
    }
