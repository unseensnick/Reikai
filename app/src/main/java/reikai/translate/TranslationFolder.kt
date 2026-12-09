package reikai.translate

import android.content.Context
import com.hippo.unifile.UniFile
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST
import kotlinx.coroutines.flow.MutableSharedFlow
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
 * and target language holding its units by cache key, beside one record per language of the chapters translated whole.
 * A write merges into its file and lands whole (`replace`), under a lock per series folder every writer shares. Each
 * series folder's file names are listed once and kept, once a listing is trusted.
 */
@Inject
@SingleIn(AppScope::class)
@ContributesBinding(AppScope::class)
class TranslationFolder(
    private val context: Context,
    private val storageManager: StorageManager,
    private val provider: NovelDownloadProvider,
) : TranslationFiles {

    // By folder, not series: two novels of one title from one source share a folder and its record of finished chapters
    private val locks = mutableMapOf<String, Mutex>()
    private val names = mutableMapOf<String, MutableSet<String>>()

    // Each folder's record of finished chapters by language, read once and kept
    private val finishedRecords = mutableMapOf<String, Map<String, String>>()

    override val finishedChanges = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = DROP_OLDEST)

    @Serializable
    private class ChapterFile(val units: Map<String, String>)

    /** The chapters of a folder translated whole into one language: each file's name before its language, to its name
     *  translated, blank for none. */
    @Serializable
    private class FinishedFile(val chapters: Map<String, String>)

    override suspend fun finish(chapter: TranslatedChapter, to: String, name: String?) = locked(chapter.owner) {
        val dir = seriesDir(chapter.owner, make = true) ?: return@locked
        val held = finishedIn(dir, to) ?: return@locked
        val base = fileBase(chapter)
        val shown = name?.takeIf { it.isNotBlank() } ?: held[base].orEmpty()
        if (held[base] != shown) writeFinished(dir, to, held + (base to shown))
    }

    override suspend fun finished(chapters: List<TranslatedChapter>, to: String): Map<Long, String> =
        chapters.groupBy { lockKey(it.owner) }.values.flatMap { own ->
            locked(own.first().owner) {
                val dir = seriesDir(own.first().owner, make = false) ?: return@locked emptyList()
                val held = finishedIn(dir, to).orEmpty()
                own.mapNotNull { chapter -> held[fileBase(chapter)]?.let { chapter.chapterId to it } }
            }
        }.toMap()

    override suspend fun dropFinished(series: TranslatedSeries) = locked(series) {
        val dir = seriesDir(series, make = false) ?: return@locked
        namesIn(dir)?.filter(::isFinishedFile)?.forEach { name ->
            if (dir.findFile(name)?.delete() != false) namesIn(dir)?.remove(name)
            synchronized(finishedRecords) { finishedRecords.remove(recordKey(dir, languageOf(name))) }
        }
        finishedChanges.tryEmit(Unit)
    }

    override suspend fun read(chapter: TranslatedChapter, to: String): Map<String, String> = locked(chapter.owner) {
        val dir = seriesDir(chapter.owner, make = false) ?: return@locked emptyMap()
        readFile(dir, fileName(chapter, to)).orEmpty()
    }

    override suspend fun write(chapter: TranslatedChapter, to: String, entries: Map<String, String>) = locked(
        chapter.owner,
    ) {
        val dir = seriesDir(chapter.owner, make = true) ?: return@locked
        val name = fileName(chapter, to)
        // A file there but unreadable is left whole: merged into nothing, it would replace every unit paid for
        val earlier = readFile(dir, name) ?: return@locked
        val merged = earlier + entries
        if (merged == earlier) return@locked
        try {
            dir.replace(context, name) {
                it.write(json.encodeToString(ChapterFile.serializer(), ChapterFile(merged)).toByteArray())
            }
            namesIn(dir)?.add(name)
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
    ): ByteArray? = locked(chapter.owner) {
        val pages = seriesDir(chapter.owner, make = false)?.findFile(pagesName(chapter, to)) ?: return@locked null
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
    ) = locked(chapter.owner) {
        val pages =
            seriesDir(chapter.owner, make = true)?.findOrMakeFolder(context, pagesName(chapter, to)) ?: return@locked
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
        val root = storageManager.getTranslationsDirectory()
        // An unlistable folder or a file that stays is reported, since what is left is read back on the next open
        val whole = root == null || root.listOrNull(context)?.map { it.delete() }?.all { it } == true
        // Only once the files are gone, so nothing a list read meanwhile kept outlives the clear
        synchronized(dirs) { dirs.clear() }
        synchronized(names) { names.clear() }
        synchronized(finishedRecords) { finishedRecords.clear() }
        finishedChanges.tryEmit(Unit)
        whole
    }

    /**
     * By the chapter's own file names, and the folder is left even when emptied: two novels of one title from one
     * source share it, and a folder's delete takes whatever the other holds. Its mark goes from every record.
     */
    override suspend fun delete(chapter: TranslatedChapter): Boolean = locked(chapter.owner) {
        val dir = seriesDir(chapter.owner, make = false) ?: return@locked true
        val base = fileBase(chapter)
        val listed = dir.listOrNull(context) ?: return@locked false
        val whole = listed.filter { file -> file.name?.let { isChapterFile(base, it) } == true }
            .map { file -> file.delete().also { if (it) namesIn(dir)?.remove(file.name) } }
            .all { it }
        namesIn(dir)?.filter(::isFinishedFile)?.map(::languageOf)?.forEach { to ->
            val held = finishedIn(dir, to) ?: return@forEach
            if (base in held) writeFinished(dir, to, held - base)
        }
        whole
    }

    private suspend fun <T> locked(series: TranslatedSeries, block: suspend () -> T): T {
        val lock = synchronized(locks) { locks.getOrPut(lockKey(series), ::Mutex) }
        return lock.withLock { withIOContext { block() } }
    }

    private fun lockKey(series: TranslatedSeries) =
        listOf(
            series.series.storedType,
            series.source,
            provider.novelDirName(series.seriesTitle),
        ).joinToString("\u0000")

    private fun recordKey(dir: UniFile, to: String) = "${dir.uri}\u0000$to"

    /** [dir]'s record of chapters finished in [to], empty when there is none, null when it could not be read. */
    private fun finishedIn(dir: UniFile, to: String): Map<String, String>? {
        synchronized(finishedRecords) { finishedRecords[recordKey(dir, to)] }?.let { return it }
        val name = finishedName(to)
        val listed = namesIn(dir) ?: return null
        val file = dir.takeIf { name in listed }?.findFile(name)
        val held = if (file == null) {
            emptyMap()
        } else {
            val text = try {
                file.openInputStream().use { it.readBytes().decodeToString() }
            } catch (e: Exception) {
                logcat(LogPriority.WARN, e) { "A record of finished translations could not be read" }
                return null
            }
            // Only a record: one read whole but corrupt is written afresh as chapters finish again
            try {
                json.decodeFromString(FinishedFile.serializer(), text).chapters
            } catch (_: SerializationException) {
                emptyMap()
            }
        }
        synchronized(finishedRecords) { finishedRecords[recordKey(dir, to)] = held }
        return held
    }

    private fun writeFinished(dir: UniFile, to: String, held: Map<String, String>) {
        val name = finishedName(to)
        try {
            dir.replace(context, name) {
                it.write(json.encodeToString(FinishedFile.serializer(), FinishedFile(held)).toByteArray())
            }
            namesIn(dir)?.add(name)
            synchronized(finishedRecords) { finishedRecords[recordKey(dir, to)] = held }
            finishedChanges.tryEmit(Unit)
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e) { "Writing a record of finished translations failed" }
        }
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

    private fun seriesDir(owner: TranslatedSeries, make: Boolean): UniFile? {
        val root = storageManager.getTranslationsDirectory() ?: return null
        val title = provider.novelDirName(owner.seriesTitle)
        val key = listOf(root.uri, owner.series.storedType, owner.source, title).joinToString("\u0000")
        synchronized(dirs) { dirs[key] }?.takeIf { it.exists() }?.let { return it }
        val sourceDir = when (owner.series) {
            is EntryId.Novel -> {
                val listed = root.listOrNull(context) ?: return null
                sourceFoldersById(listed)[provider.sourceFolderKey(owner.source)]
                    ?: if (make) root.findOrMakeFolder(context, provider.sourceDirName(owner.source)) else null
            }
            // A manga's under a folder of their own, by source id, so no novel source's folder can share their name
            is EntryId.Manga -> {
                val mangas =
                    root.findFile(MANGA_FOLDER) ?: if (make) root.findOrMakeFolder(context, MANGA_FOLDER) else null
                mangas?.findFile(owner.source)
                    ?: if (make) mangas?.findOrMakeFolder(context, owner.source) else null
            }
        }
        val dir =
            sourceDir?.findFolderRecovering(title) ?: if (make) sourceDir?.findOrMakeFolder(context, title) else null
        if (dir != null) synchronized(dirs) { dirs[key] = dir }
        return dir
    }

    // Null while the folder cannot be listed, a provider still loading say, and then nothing is kept: a listing read as
    // empty would let a write replace a file it never saw
    private fun namesIn(dir: UniFile): MutableSet<String>? = synchronized(names) {
        names[dir.uri.toString()]
            ?: dir.listOrNull(context)?.mapNotNullTo(mutableSetOf()) {
                it.name
            }?.also { names[dir.uri.toString()] = it }
    }

    /** The file's units, empty when there is none, null when there is one that could not be read. */
    private fun readFile(dir: UniFile, name: String): Map<String, String>? {
        if (name !in (namesIn(dir) ?: return null)) return emptyMap()
        // Listed but not found now, which a failing provider also answers: unreadable, and listed afresh next time
        val file = dir.findFile(name) ?: run {
            synchronized(names) { names.remove(dir.uri.toString()) }
            return null
        }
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
            namesIn(dir)?.remove(name)
            emptyMap()
        }
    }

    internal companion object {
        private val json = Json { ignoreUnknownKeys = true }
        private const val SET_ASIDE = ".unreadable"
        private const val MANGA_FOLDER = "manga"
        private const val PAGES = ".pages"
        private const val PAGE = ".webp"

        // Never a chapter's file: a chapter's name always ends in its url's hash
        private const val FINISHED = "finished."
        private const val JSON = ".json"

        private fun finishedName(to: String) = "$FINISHED$to$JSON"

        private fun isFinishedFile(name: String) = name.startsWith(FINISHED) && name.endsWith(JSON)

        private fun languageOf(finishedName: String) = finishedName.removePrefix(FINISHED).removeSuffix(JSON)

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
