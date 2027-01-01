package reikai.domain.download

import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.data.download.DownloadProvider
import logcat.logcat
import tachiyomi.domain.source.service.SourceManager

/**
 * Whether a title change may move an entry's download [folder] to [newName], for both types. Folders are named by
 * title within a source, so a folder another entry there is named onto ([otherEntryFolders]) holds its downloads
 * too, and a name another folder holds belongs to that title, which storage would dodge with a "name (1)" no entry
 * is named onto. A change of letter case alone passes, since a case-blind disk finds the folder itself at its new name.
 * The rename itself is `UniFile.rename`, which both types and DownloadManager.renameManga call.
 */
fun movesDownloadFolder(folder: UniFile, newName: String, otherEntryFolders: Collection<String>): Boolean {
    val name = folder.name ?: return false
    val shared = sharesDownloadFolder(name, otherEntryFolders)
    val taken = !name.equals(newName, ignoreCase = true) && folder.parentFile?.findFile(newName) != null
    if (shared) logcat(TAG) { "A download folder stays: another entry on its source is named onto it" }
    if (taken) logcat(TAG) { "A download folder stays: its new name is already taken" }
    return !shared && !taken
}

/**
 * Whether the download folder [folderName] is one another entry on its source is named onto ([otherEntryFolders]),
 * so it holds that entry's downloads too. Names match ignoring case, as a case-blind disk and UniFile find them.
 * A title change leaves such a folder in place, and a series delete takes only its own chapters from it.
 */
fun sharesDownloadFolder(folderName: String, otherEntryFolders: Collection<String>): Boolean =
    otherEntryFolders.any { it.equals(folderName, ignoreCase = true) }

private const val TAG = "DownloadFolderRename"

/** The sources whose downloads are in [id]'s source folder: a source of the same name and language shares it. */
internal suspend fun SourceManager.sharingDownloadFolder(id: Long, provider: DownloadProvider): Set<Long> {
    val folder = provider.getSourceDirName(getOrStub(id))
    return (getAll() + getStubSources())
        .filter { provider.getSourceDirName(it).equals(folder, ignoreCase = true) }
        .mapTo(hashSetOf(id)) { it.id }
}
