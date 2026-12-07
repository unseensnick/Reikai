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
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import logcat.LogPriority
import reikai.domain.entry.EntryId
import reikai.domain.entry.storedType
import reikai.novel.download.NovelDownloadProvider
import reikai.novel.download.sourceFoldersById
import reikai.storage.IN_FLIGHT_SUFFIX
import reikai.storage.findFolderRecovering
import reikai.storage.findOrMakeFolder
import reikai.storage.listOrNull
import reikai.storage.replace
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.storage.service.StorageManager

/**
 * Translated chapters in the storage folder's `translations`, laid out as novel downloads are (the source's folder,
 * then the series', by [NovelDownloadProvider]'s names; a manga's under `manga`, by source id), one file per chapter
 * and target language holding its units by cache key. A write merges into the file and lands whole (`replace`),
 * under a lock per series every writer shares. Each series folder's file names are listed once and kept.
 */
@Inject
@SingleIn(AppScope::class)
@ContributesBinding(AppScope::class)
class TranslationFolder(
    private val context: Context,
    private val storageManager: StorageManager,
    private val provider: NovelDownloadProvider,
) : TranslationFiles {

    private val locks = mutableMapOf<EntryId, Mutex>()
    private val names = mutableMapOf<String, MutableSet<String>>()

    @Serializable
    private class ChapterFile(val units: Map<String, String>)

    override suspend fun read(chapter: TranslatedChapter, to: String): Map<String, String> = locked(chapter) {
        val dir = seriesDir(chapter, make = false) ?: return@locked emptyMap()
        readFile(dir, fileName(chapter, to)).orEmpty()
    }

    override suspend fun write(chapter: TranslatedChapter, to: String, entries: Map<String, String>) = locked(chapter) {
        val dir = seriesDir(chapter, make = true) ?: return@locked
        val name = fileName(chapter, to)
        // A file there but unreadable is left whole: merged into nothing, it would replace every unit paid for
        val earlier = readFile(dir, name) ?: return@locked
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

    /** A manga chapter's processed page [index] whose pixels [key] decided, in [to]; null when none is kept. */
    suspend fun readPage(
        chapter: TranslatedChapter,
        to: String,
        index: Int,
        key: String,
    ): ByteArray? = locked(chapter) {
        val pages = seriesDir(chapter, make = false)?.findFile(pagesName(chapter, to)) ?: return@locked null
        try {
            pages.findFile(pageName(index, key))?.openInputStream()?.use { it.readBytes() }
        } catch (e: Exception) {
            logcat(LogPriority.WARN, e) { "A processed page could not be read" }
            null
        }
    }

    /**
     * Keeps a processed page in its chapter's page folder beside the chapter's text, in place of the page's earlier
     * file, which a change of engine, prompt or language left behind under another key.
     */
    suspend fun writePage(
        chapter: TranslatedChapter,
        to: String,
        index: Int,
        key: String,
        bytes: ByteArray,
    ) = locked(chapter) {
        val pages = seriesDir(chapter, make = true)?.findOrMakeFolder(context, pagesName(chapter, to)) ?: return@locked
        val name = pageName(index, key)
        try {
            pages.replace(context, name, bytes.size.toLong()) { it.write(bytes) }
            pages.listOrNull(context).orEmpty()
                .filter { it.name?.let { other -> other != name && other.startsWith("$index.") } == true }
                .forEach { it.delete() }
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e) { "Writing a processed page to the storage folder failed" }
        }
    }

    override suspend fun clearAll(): Boolean = withIOContext {
        synchronized(dirs) { dirs.clear() }
        synchronized(names) { names.clear() }
        val root = storageManager.getTranslationsDirectory() ?: return@withIOContext true
        // An unlistable folder or a file that stays is reported, since what is left is read back on the next open
        val listed = root.listOrNull(context) ?: return@withIOContext false
        listed.map { it.delete() }.all { it }
    }

    /**
     * By the chapter's own file names, and the folder is left even when emptied: two novels of one title from one
     * source share it, the other is not under this lock, and a folder's delete takes whatever it holds by then.
     */
    override suspend fun delete(chapter: TranslatedChapter): Boolean = locked(chapter) {
        val dir = seriesDir(chapter, make = false) ?: return@locked true
        val base = fileBase(chapter)
        val listed = dir.listOrNull(context) ?: return@locked false
        listed.filter { file -> file.name?.let { isChapterFile(base, it) } == true }
            .map { file -> file.delete().also { if (it) namesIn(dir).remove(file.name) } }
            .all { it }
    }

    private suspend fun <T> locked(chapter: TranslatedChapter, block: suspend () -> T): T {
        val lock = synchronized(locks) { locks.getOrPut(chapter.series, ::Mutex) }
        return lock.withLock { withIOContext { block() } }
    }

    private fun fileName(chapter: TranslatedChapter, to: String) = fileBase(chapter) + ".$to.json"

    private fun pagesName(chapter: TranslatedChapter, to: String) = fileBase(chapter) + ".$to$PAGES"

    private fun pageName(index: Int, key: String) = "$index.$key$PAGE"

    // Always with the url's hash, whatever the downloads' setting: two chapters of one name share no file
    private fun fileBase(chapter: TranslatedChapter) =
        provider.chapterFileName(chapter.chapterName, chapter.chapterUrl, enableChapterNameHash = true)
            .removeSuffix(".html")

    // Folders found, by root and then source and title, kept so a lookup lists the root once per run
    private val dirs = mutableMapOf<String, UniFile>()

    private fun seriesDir(chapter: TranslatedChapter, make: Boolean): UniFile? {
        val root = storageManager.getTranslationsDirectory() ?: return null
        val title = provider.novelDirName(chapter.seriesTitle)
        val key = listOf(root.uri, chapter.series.storedType, chapter.source, title).joinToString("\u0000")
        synchronized(dirs) { dirs[key] }?.takeIf { it.exists() }?.let { return it }
        val sourceDir = when (chapter.series) {
            is EntryId.Novel -> {
                val listed = root.listOrNull(context) ?: return null
                sourceFoldersById(listed)[provider.sourceFolderKey(chapter.source)]
                    ?: if (make) root.findOrMakeFolder(context, provider.sourceDirName(chapter.source)) else null
            }
            // A manga's under a folder of their own, by source id, so no novel source's folder can share their name
            is EntryId.Manga -> {
                val mangas =
                    root.findFile(MANGA_FOLDER) ?: if (make) root.findOrMakeFolder(context, MANGA_FOLDER) else null
                mangas?.findFile(chapter.source)
                    ?: if (make) mangas?.findOrMakeFolder(context, chapter.source) else null
            }
        }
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

    /** The file's units, empty when there is none, null when there is one that could not be read. */
    private fun readFile(dir: UniFile, name: String): Map<String, String>? {
        if (name !in namesIn(dir)) return emptyMap()
        // Listed once but gone since: there is nothing to keep
        val file = dir.findFile(name) ?: return emptyMap<String, String>().also { namesIn(dir).remove(name) }
        val text = try {
            file.openInputStream().use { it.readBytes().decodeToString() }
        } catch (e: Exception) {
            logcat(LogPriority.WARN, e) { "A chapter's translation file could not be read" }
            return null
        }
        return try {
            json.decodeFromString(ChapterFile.serializer(), text).units
        } catch (e: SerializationException) {
            // Read whole but not a translation file: kept aside for a look, so the chapter is stored again
            logcat(LogPriority.WARN, e) { "A chapter's translation file is corrupt and was set aside" }
            val _ = file.renameTo("$name$SET_ASIDE")
            namesIn(dir).remove(name)
            emptyMap()
        }
    }

    internal companion object {
        private val json = Json { ignoreUnknownKeys = true }
        private const val SET_ASIDE = ".unreadable"
        private const val MANGA_FOLDER = "manga"
        private const val PAGES = ".pages"
        private const val PAGE = ".webp"

        /**
         * Whether [name] is one of the files of the chapter whose names start [base]: its file in a language, its folder
         * of processed pages, or what a write left beside its file (in flight, the copy stepping aside, one set aside
         * unreadable). Another chapter's name that merely starts the same, `Chapter 1.5` beside `Chapter 1`, is not.
         */
        fun isChapterFile(base: String, name: String): Boolean =
            name.startsWith("$base.") && FILE_TAIL.matches(name.substring(base.length))

        private val FILE_TAIL =
            Regex(
                """\.[A-Za-z]{2,3}(?:-[A-Za-z0-9]+)*(?:\.json(?:$IN_FLIGHT_SUFFIX|(?: \(\d+\))?\.old|${Regex.escape(
                    SET_ASIDE,
                )})?|${Regex.escape(PAGES)})""",
            )
    }
}
