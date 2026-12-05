package reikai.novel.translate

import android.content.Context
import com.hippo.unifile.UniFile
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import logcat.LogPriority
import reikai.novel.download.NovelDownloadProvider
import reikai.novel.download.sourceFoldersById
import reikai.storage.findFolderRecovering
import reikai.storage.findOrMakeFolder
import reikai.storage.listOrNull
import reikai.storage.replace
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.storage.service.StorageManager

/**
 * Translated chapters in the storage folder's `translations`, laid out as novel downloads are (the source's folder,
 * then the novel's, by [NovelDownloadProvider]'s names), one file per chapter and target language holding its units
 * by cache key. A write merges into the file and lands whole (`replace`), under a lock per novel every writer
 * shares. Each novel folder's file names are listed once and kept, so a miss lists no folder again.
 */
@Inject
@SingleIn(AppScope::class)
@ContributesBinding(AppScope::class)
class TranslationFolder(
    private val context: Context,
    private val storageManager: StorageManager,
    private val provider: NovelDownloadProvider,
) : TranslationFiles {

    private val locks = mutableMapOf<Long, Mutex>()
    private val names = mutableMapOf<String, MutableSet<String>>()

    @Serializable
    private class ChapterFile(val units: Map<String, String>)

    override suspend fun read(chapter: TranslatedChapter, to: String): Map<String, String> = locked(chapter) {
        val dir = novelDir(chapter, make = false) ?: return@locked emptyMap()
        readFile(dir, fileName(chapter, to))
    }

    override suspend fun write(chapter: TranslatedChapter, to: String, entries: Map<String, String>) = locked(chapter) {
        val dir = novelDir(chapter, make = true) ?: return@locked
        val name = fileName(chapter, to)
        val earlier = readFile(dir, name)
        val merged = earlier + entries
        if (merged == earlier) return@locked
        try {
            dir.replace(context, name) {
                it.write(json.encodeToString(ChapterFile.serializer(), ChapterFile(merged)).toByteArray())
            }
            namesIn(dir).add(name)
        } catch (e: Exception) {
            // The cache still holds the units; only the durable copy is missing
            logcat(LogPriority.ERROR, e) { "Writing a chapter's translation to the storage folder failed" }
        }
    }

    override suspend fun clearAll() = withIOContext {
        val root = storageManager.getTranslationsDirectory() ?: return@withIOContext
        root.listOrNull(context).orEmpty().forEach { it.delete() }
        synchronized(dirs) { dirs.clear() }
        synchronized(names) { names.clear() }
    }

    private suspend fun <T> locked(chapter: TranslatedChapter, block: suspend () -> T): T {
        val lock = synchronized(locks) { locks.getOrPut(chapter.novelId, ::Mutex) }
        return lock.withLock { withIOContext { block() } }
    }

    private fun fileName(chapter: TranslatedChapter, to: String) =
        provider.chapterFileName(chapter.chapterName, chapter.chapterUrl).removeSuffix(".html") + ".$to.json"

    // Folders found, by root and then source and title, kept so a lookup lists the root once per run
    private val dirs = mutableMapOf<String, UniFile>()

    private fun novelDir(chapter: TranslatedChapter, make: Boolean): UniFile? {
        val root = storageManager.getTranslationsDirectory() ?: return null
        val title = provider.novelDirName(chapter.novelTitle)
        val key = "${root.uri}\u0000${provider.sourceFolderKey(chapter.source)}\u0000$title"
        synchronized(dirs) { dirs[key] }?.takeIf { it.exists() }?.let { return it }
        val listed = root.listOrNull(context) ?: return null
        val sourceDir = sourceFoldersById(listed)[provider.sourceFolderKey(chapter.source)]
            ?: if (make) root.findOrMakeFolder(context, provider.sourceDirName(chapter.source)) else null
        val dir =
            sourceDir?.findFolderRecovering(title) ?: if (make) sourceDir?.findOrMakeFolder(context, title) else null
        if (dir != null) synchronized(dirs) { dirs[key] = dir }
        return dir
    }

    private fun namesIn(dir: UniFile): MutableSet<String> = synchronized(names) {
        names.getOrPut(dir.uri.toString()) {
            dir.listOrNull(context).orEmpty().mapNotNullTo(mutableSetOf()) { it.name }
        }
    }

    private fun readFile(dir: UniFile, name: String): Map<String, String> {
        if (name !in namesIn(dir)) return emptyMap()
        return try {
            val text =
                dir.findFile(name)?.openInputStream()?.use { it.readBytes().decodeToString() } ?: return emptyMap()
            json.decodeFromString(ChapterFile.serializer(), text).units
        } catch (e: Exception) {
            logcat(LogPriority.WARN, e) { "A chapter's translation file could not be read" }
            emptyMap()
        }
    }

    private companion object {
        val json = Json { ignoreUnknownKeys = true }
    }
}
