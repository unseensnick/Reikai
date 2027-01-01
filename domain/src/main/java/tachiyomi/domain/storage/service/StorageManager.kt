package tachiyomi.domain.storage.service

import android.content.Context
import android.net.Uri
import androidx.core.net.toUri
import com.hippo.unifile.UniFile
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.util.storage.DiskUtil
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.shareIn
import logcat.LogPriority
import mihon.core.metro.AppCoroutineScope
import reikai.storage.findOrMakeFolder
import tachiyomi.core.common.util.system.logcat
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

@Inject
@SingleIn(AppScope::class)
class StorageManager(
    @AppCoroutineScope private val scope: CoroutineScope,
    private val context: Context,
    private val storagePreferences: StoragePreferences, // RK: kept to ask again
) {

    @Volatile
    private var baseDirLazy: Lazy<UniFile?> = lazy { getBaseDir(storagePreferences.baseStorageDirectory.get()) }
    private val baseDir: UniFile?
        // RK: asked again while missing, since a card put in after the app started would stay missing until a restart
        get() = baseDirLazy.value ?: getBaseDir(storagePreferences.baseStorageDirectory.get())
            ?.also { baseDirLazy = lazyOf(it) }

    // On SAF, createDirectory lists the whole base directory to find an existing child, so a resolved child
    // is reused while it's under the current base directory and still exists; it can be deleted outside the app
    private val childDirectories = ConcurrentHashMap<String, Pair<UniFile, UniFile>>()

    private val _changes: Channel<Unit> = Channel(Channel.UNLIMITED)
    val changes = _changes.receiveAsFlow()
        .shareIn(scope, SharingStarted.Lazily, 1)

    init {
        storagePreferences.baseStorageDirectory.changes()
            .drop(1)
            .distinctUntilChanged()
            .onEach { uri ->
                baseDirLazy = lazyOf(getBaseDir(uri))
                val _ = baseDir?.let { parent ->
                    // RK --> made only past a trusted listing, since a failed lookup would make "downloads (1)"
                    val _ = parent.findOrMakeFolder(context, AUTOMATIC_BACKUPS_PATH)
                    val _ = parent.findOrMakeFolder(context, LOCAL_SOURCE_PATH)
                    parent.findOrMakeFolder(context, DOWNLOADS_PATH).also {
                        DiskUtil.createNoMediaFile(it, context)
                    }
                    // RK <--
                    // RK --> light-novel chapter downloads, separate from manga downloads, the
                    // reader fonts the user imports or downloads, and the local novels
                    parent.findOrMakeFolder(context, NOVEL_DOWNLOADS_PATH).also {
                        DiskUtil.createNoMediaFile(it, context)
                    }
                    val _ = parent.findOrMakeFolder(context, FONTS_PATH)
                    parent.findOrMakeFolder(context, LOCAL_NOVELS_PATH)
                    // RK <--
                }
                _changes.send(Unit)
            }
            .launchIn(scope)
    }

    private fun getBaseDir(uri: String): UniFile? {
        return UniFile.fromUri(context, uri.toUri())
            .takeIf { it?.exists() == true }
    }

    // RK --> mihonapp/mihon#3510 (open upstream): a picked folder is used only once a download's writes work in it
    fun canWriteTo(uri: Uri): Boolean {
        var testDir: UniFile? = null
        var cleanupSuccessful = false

        return try {
            val baseDir = UniFile.fromUri(context, uri)
                ?.takeIf { it.exists() && it.isDirectory }
                ?: return false

            for (path in STORAGE_CHILD_PATHS) {
                if (baseDir.findFile(path)?.isDirectory == false) return false
            }

            val createdTestDir = baseDir.createDirectory("$STORAGE_TEST_DIR_PREFIX${UUID.randomUUID()}") ?: return false
            testDir = createdTestDir

            val downloadsDir = createdTestDir.createDirectory(DOWNLOADS_PATH) ?: return false
            if (createdTestDir.createDirectory(DOWNLOADS_PATH) == null) return false

            val sourceDir = downloadsDir.createDirectory(STORAGE_TEST_SOURCE_DIR) ?: return false
            if (downloadsDir.createDirectory(STORAGE_TEST_SOURCE_DIR) == null) return false

            val mangaDir = sourceDir.createDirectory(STORAGE_TEST_MANGA_DIR) ?: return false
            if (sourceDir.createDirectory(STORAGE_TEST_MANGA_DIR) == null) return false

            var chapterDir = mangaDir.createDirectory(STORAGE_TEST_CHAPTER_DIR_TMP) ?: return false
            var pageFile = chapterDir.createFile(STORAGE_TEST_PAGE_FILE_TMP) ?: return false

            pageFile.openOutputStream().use { output ->
                output.write(STORAGE_TEST_CONTENT)
            }

            if (!pageFile.renameTo(STORAGE_TEST_PAGE_FILE)) return false
            pageFile = chapterDir.findFile(STORAGE_TEST_PAGE_FILE) ?: return false
            pageFile.openInputStream().use { input ->
                if (input.read() != STORAGE_TEST_CONTENT.first().toInt()) return false
            }
            if (chapterDir.listFiles().orEmpty().none { it.name == STORAGE_TEST_PAGE_FILE }) return false

            val comicInfoFile = chapterDir.createFile(STORAGE_TEST_COMIC_INFO_FILE) ?: return false
            comicInfoFile.openOutputStream().use { output ->
                output.write(STORAGE_TEST_COMIC_INFO_CONTENT)
            }

            val archiveFile = mangaDir.createFile(STORAGE_TEST_ARCHIVE_FILE_TMP) ?: return false
            archiveFile.openOutputStream().use { output ->
                output.write(STORAGE_TEST_CONTENT)
            }
            if (!archiveFile.renameTo(STORAGE_TEST_ARCHIVE_FILE)) return false
            if (mangaDir.findFile(STORAGE_TEST_ARCHIVE_FILE) == null) return false

            if (!chapterDir.renameTo(STORAGE_TEST_CHAPTER_DIR)) return false
            chapterDir = mangaDir.findFile(STORAGE_TEST_CHAPTER_DIR) ?: return false
            pageFile = chapterDir.findFile(STORAGE_TEST_PAGE_FILE) ?: return false
            if (chapterDir.findFile(STORAGE_TEST_COMIC_INFO_FILE) == null) return false
            if (chapterDir.listFiles().orEmpty().none { it.name == pageFile.name }) return false

            DiskUtil.createNoMediaFile(chapterDir, context)

            cleanupSuccessful = createdTestDir.delete()
            cleanupSuccessful
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            logcat(LogPriority.ERROR, e)
            false
        } finally {
            if (!cleanupSuccessful) {
                testDir?.let(::deleteStorageTestFile)
            }
        }
    }

    private fun deleteStorageTestFile(file: UniFile) {
        try {
            file.listFiles().orEmpty().forEach(::deleteStorageTestFile)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            logcat(LogPriority.ERROR, e)
        }

        try {
            if (!file.delete()) {
                logcat(LogPriority.ERROR) { "Failed to delete storage test file: ${file.uri}" }
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            logcat(LogPriority.ERROR, e)
        }
    }
    // RK <--

    fun getAutomaticBackupsDirectory(): UniFile? {
        return getChildDirectory(AUTOMATIC_BACKUPS_PATH)
    }

    fun getDownloadsDirectory(): UniFile? {
        return getChildDirectory(DOWNLOADS_PATH)
    }

    fun getLocalSourceDirectory(): UniFile? {
        return getChildDirectory(LOCAL_SOURCE_PATH)
    }

    private fun getChildDirectory(name: String): UniFile? {
        val parent = baseDir ?: return null
        childDirectories[name]
            ?.takeIf { (cachedParent, directory) -> cachedParent === parent && directory.exists() }
            ?.let { (_, directory) -> return directory }
        return parent.findOrMakeFolder(context, name)?.also { childDirectories[name] = parent to it } // RK: as init
    }

    // RK --> light-novel chapter downloads
    fun getNovelDownloadsDirectory(): UniFile? {
        return getChildDirectory(NOVEL_DOWNLOADS_PATH)
    }

    /** Reader fonts the user imported or downloaded. Deliberately not marked `.nomedia`: these are the
     *  user's own files and a file manager should show them. */
    fun getFontsDirectory(): UniFile? {
        return getChildDirectory(FONTS_PATH)
    }

    /** The local novel source's books, a folder per series, beside the manga local source's `local`. */
    fun getLocalNovelsDirectory(): UniFile? {
        return getChildDirectory(LOCAL_NOVELS_PATH)
    }

    /** Saved translations of manga and novels alike, by content type, source and series, kept apart from the cache. */
    fun getTranslationsDirectory(): UniFile? {
        return getChildDirectory(TRANSLATIONS_PATH)
    }
    // RK <--
}

private const val AUTOMATIC_BACKUPS_PATH = "autobackup"
private const val DOWNLOADS_PATH = "downloads"
private const val LOCAL_SOURCE_PATH = "local"

// RK: light-novel chapter downloads, the reader fonts the user adds, the local novels, and both types' translations
private const val NOVEL_DOWNLOADS_PATH = "novel_downloads"
private const val FONTS_PATH = "fonts"
private const val LOCAL_NOVELS_PATH = "localnovels"
private const val TRANSLATIONS_PATH = "translations"

// RK --> mihonapp/mihon#3510 (open upstream), with Reikai's novel folders in the children a file must not block
private val STORAGE_CHILD_PATHS = listOf(
    AUTOMATIC_BACKUPS_PATH,
    DOWNLOADS_PATH,
    LOCAL_SOURCE_PATH,
    NOVEL_DOWNLOADS_PATH,
    FONTS_PATH,
    LOCAL_NOVELS_PATH,
    TRANSLATIONS_PATH,
)
private const val STORAGE_TEST_DIR_PREFIX = "reikai_storage_test_"
private const val STORAGE_TEST_SOURCE_DIR = "source"
private const val STORAGE_TEST_MANGA_DIR = "manga"
private const val STORAGE_TEST_CHAPTER_DIR_TMP = "chapter_tmp"
private const val STORAGE_TEST_CHAPTER_DIR = "chapter"
private const val STORAGE_TEST_PAGE_FILE_TMP = "001.tmp"
private const val STORAGE_TEST_PAGE_FILE = "001.jpg"
private const val STORAGE_TEST_COMIC_INFO_FILE = "ComicInfo.xml"
private const val STORAGE_TEST_ARCHIVE_FILE_TMP = "chapter.cbz_tmp"
private const val STORAGE_TEST_ARCHIVE_FILE = "chapter.cbz"
private val STORAGE_TEST_CONTENT = byteArrayOf(0)
private val STORAGE_TEST_COMIC_INFO_CONTENT = "<ComicInfo />".toByteArray()
// RK <--
