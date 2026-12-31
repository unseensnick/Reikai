package reikai.translate

import android.content.Context
import com.hippo.unifile.UniFile
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.util.lang.Hash
import eu.kanade.tachiyomi.util.storage.DiskUtil
import kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import logcat.LogPriority
import reikai.data.translate.TranslationFileBindings
import reikai.domain.entry.EntryId
import reikai.domain.entry.storedType
import reikai.domain.library.StoredType
import reikai.domain.translate.CachedChapter
import reikai.domain.translate.EntryTranslationSettingsRepository
import reikai.storage.IN_FLIGHT_SUFFIX
import reikai.storage.SET_ASIDE_SUFFIX
import reikai.storage.copyVerified
import reikai.storage.deleteFile
import reikai.storage.deleteTree
import reikai.storage.findOrMakeFolder
import reikai.storage.list
import reikai.storage.listOrNull
import reikai.storage.recoverSetAside
import reikai.storage.rename
import reikai.storage.replace
import reikai.storage.retireMoved
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.storage.service.StorageManager
import java.util.TreeSet
import java.util.UUID

/**
 * Translated chapters in the storage folder's `translations`, under the content type, the source and the series'
 * address there (hashed, so a title the source changes keeps its folder), one file per chapter and target language
 * named by the chapter's address, holding its units by cache key, beside one record per language of the chapters
 * translated whole, the chapters' names, and the old epochs answers were once keyed by (`series.json`, read only).
 * A write merges into its file and lands whole (`replace`), under a lock per series folder every writer shares. Each
 * series folder's file names are listed once and kept, once a listing is trusted.
 */
@SingleIn(AppScope::class)
@ContributesBinding(AppScope::class)
class TranslationFolder internal constructor(
    private val context: Context,
    private val storageManager: StorageManager,
    private val addresses: suspend () -> Map<CachedChapter, String> = { emptyMap() },
    private val activeLinks: suspend (EntryId) -> Map<String, String> = { emptyMap() },
    private val made: (TranslatedSeries) -> Unit = {},
) : TranslationFiles {

    @Inject constructor(
        context: Context,
        storageManager: StorageManager,
        bindings: TranslationFileBindings,
        due: TranslationLinksDue,
    ) : this(
        context,
        storageManager,
        bindings::addresses,
        { bindings.activeLinks(it.storedType, it.rawId) },
        { due.add(it.series) },
    )

    private val locks = mutableMapOf<String, Mutex>()

    // In any letter case, as a write finds the file it replaces
    private val names = mutableMapOf<String, TreeSet<String>>()

    // Each folder's record of finished chapters by language, read once and kept
    private val finishedRecords = mutableMapOf<String, Map<String, String>>()

    // Each names file read whole, by its folder and name, as none is ever added to
    private val namesFiles = mutableMapOf<String, NamesFile>()

    override val finishedChanges = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = DROP_OLDEST)

    @Serializable
    private class ChapterFile(val units: Map<String, String>)

    /** The chapters of a folder translated whole into one language: each file's name before its language, to its name
     *  translated, blank for none. */
    @Serializable
    private class FinishedFile(val chapters: Map<String, String>)

    /** The names one request answered. */
    @Serializable
    private data class NamesFile(val names: List<KeptName> = emptyList())

    /** A [NameAnswer], for the chapters whose files' names start [of]. */
    @Serializable
    private data class KeptName(
        val asked: String,
        val answer: String,
        val key: String,
        val at: Long,
        val apart: Boolean,
        val of: Set<String>,
        val engine: String? = null,
    )

    override suspend fun finish(chapter: TranslatedChapter, to: String, name: String?) = locked(chapter.owner) {
        val dir = seriesDir(chapter.owner, make = true).dir ?: return@locked false
        val held = finishedIn(dir, to) ?: return@locked false
        val base = fileBase(chapter)
        val shown = name?.takeIf { it.isNotBlank() } ?: held[base].orEmpty()
        if (held[base] == shown) return@locked false
        writeFinished(dir, to, held + (base to shown))
    }

    override suspend fun finished(chapters: List<TranslatedChapter>, to: String): Map<Long, String>? =
        perSeries(chapters, missing = emptyList(), unknown = null) { dir, own ->
            val held = finishedIn(dir, to) ?: return@perSeries null
            own.mapNotNull { chapter -> held[fileBase(chapter)]?.let { chapter.chapterId to it } }
        }.takeIf { null !in it }?.filterNotNull()?.flatten()?.toMap()

    override suspend fun read(chapter: TranslatedChapter, to: String): Map<String, String>? = locked(chapter.owner) {
        when (val found = seriesDir(chapter.owner, make = false)) {
            is Lookup.Found -> readFile(found.dir, fileName(chapter, to))
            Lookup.Missing -> emptyMap()
            Lookup.Unknown -> null
        }
    }

    override suspend fun write(chapter: TranslatedChapter, to: String, entries: Map<String, String>) = locked(
        chapter.owner,
    ) {
        val dir = seriesDir(chapter.owner, make = true).dir ?: return@locked false
        // A second time by a fresh listing, as a refusal forgets the one that missed what is there
        merge(dir, fileName(chapter, to), entries) || merge(dir, fileName(chapter, to), entries)
    }

    private fun merge(dir: UniFile, name: String, entries: Map<String, String>): Boolean {
        // A file there but unreadable is left whole: merged into nothing, it would replace every unit paid for
        val earlier = readFile(dir, name) ?: return false
        val merged = earlier + entries
        if (merged == earlier) return true
        // A failure leaves the cache holding the units; only the durable copy is missing
        val bytes = json.encodeToString(ChapterFile.serializer(), ChapterFile(merged)).toByteArray()
        return replaceListed(dir, name, bytes, "A chapter's translation")
    }

    override suspend fun readPage(chapter: TranslatedChapter, to: String, index: Int, key: String) =
        readKept(chapter, to, pageName(index, key))

    override suspend fun readRecord(chapter: TranslatedChapter, to: String, index: Int, key: String) =
        readKept(chapter, to, recordName(index, key))

    override suspend fun writePage(
        chapter: TranslatedChapter,
        to: String,
        index: Int,
        key: String,
        bytes: ByteArray,
        isCurrent: () -> Boolean,
    ) = writeKept(chapter, to, pageName(index, key), "$index.".takeIf { index >= 0 }, bytes, isCurrent)

    override suspend fun readUnfinishedPage(chapter: TranslatedChapter, to: String, index: Int, key: String) =
        readKept(chapter, to, pageName(index, key + UNFINISHED))

    override suspend fun writeUnfinishedPage(
        chapter: TranslatedChapter,
        to: String,
        index: Int,
        key: String,
        bytes: ByteArray,
        isCurrent: () -> Boolean,
    ) = writeKept(chapter, to, pageName(index, key + UNFINISHED), null, bytes, isCurrent)

    override suspend fun writeRecord(
        chapter: TranslatedChapter,
        to: String,
        index: Int,
        key: String,
        bytes: ByteArray,
        isCurrent: () -> Boolean,
    ) = writeKept(chapter, to, recordName(index, key), "$RECORD$index.".takeIf { index >= 0 }, bytes, isCurrent)

    // A file in [chapter]'s pages folder: a drawn page or a page's read record
    private suspend fun readKept(
        chapter: TranslatedChapter,
        to: String,
        name: String,
    ): KeptPage = locked(chapter.owner) {
        val dir = when (val found = seriesDir(chapter.owner, make = false)) {
            is Lookup.Found -> found.dir
            Lookup.Missing -> return@locked KeptPage.None
            Lookup.Unknown -> return@locked KeptPage.Unknown
        }
        // By the kept listings, so a chapter's pages not drawn yet cost no listing each
        val pages = when (val found = listedChild(dir, pagesName(chapter, to))) {
            is Lookup.Found -> found.dir
            Lookup.Missing -> return@locked KeptPage.None
            Lookup.Unknown -> return@locked KeptPage.Unknown
        }
        when (val read = readListed(pages, name, "A processed page")) {
            is Listed.Read -> KeptPage.of(read.bytes)
            Listed.Absent -> KeptPage.None
            Listed.Unknown -> KeptPage.Unknown
        }
    }

    // [name] in place of the files of the same page and kind, those starting [same]; none replaced without one
    private suspend fun writeKept(
        chapter: TranslatedChapter,
        to: String,
        name: String,
        same: String?,
        bytes: ByteArray,
        isCurrent: () -> Boolean,
    ): PageWrite = locked(chapter.owner) {
        if (!isCurrent()) return@locked PageWrite.SUPERSEDED
        val dir = seriesDir(chapter.owner, make = true).dir ?: return@locked PageWrite.NOT_STORED
        val folder = pagesName(chapter, to)
        val pages = dir.findOrMakeFolder(context, folder) ?: return@locked PageWrite.NOT_STORED
        namesIn(dir)?.add(folder)
        if (!replaceListed(
                pages,
                name,
                bytes,
                "A processed page",
                isPage = true,
            )
        ) {
            return@locked PageWrite.NOT_STORED
        }
        // The page's files under other keys, by the kept listing; one left only costs space, so the page counts as
        // kept either way. A strip seam's (a negative index) are all kept, since a page drawn under another key may
        // still hold its patch and must find the reading that patch came from, and an unfinished page takes none away
        if (same == null) return@locked PageWrite.KEPT
        namesIn(pages)?.filter { it != name && it.startsWith(same) }?.forEach { other ->
            pages.findFile(other)?.deleteListed(pages, UniFile::delete)
        }
        PageWrite.KEPT
    }

    override suspend fun writeNames(
        names: Map<TranslatedChapter, Collection<NameAnswer>>,
        to: String,
    ): Boolean {
        val owner = names.keys.firstOrNull()?.owner ?: return true
        return locked(owner) {
            val dir = seriesDir(owner, make = true).dir ?: return@locked false
            val kept = names.flatMap { (chapter, own) -> own.map { it to fileBase(chapter) } }
                .groupBy({ it.first }) { it.second }
                .map { (name, of) -> name.run { KeptName(asked, answer, key, at, apart, of.toSet(), engine) } }
            writeNamesFile(dir, newNamesFile(to), NamesFile(kept)).also { if (it) gatherNames(dir, to) }
        }
    }

    // A chapter translated by itself files one name, so once many files are small they become one, or a long series would
    // be read from a file a chapter. The small ones go only once it is read back whole, as a provider can end a write early
    // without failing; one that stays holds nothing else. One read as empty may be there where the listing left it out
    private fun gatherNames(dir: UniFile, to: String) {
        val files = namesIn(dir).orEmpty().filter { isNamesFile(it) && it.startsWith("$NAMES$to.") }
        if (files.size < SMALL_FILES) return
        fun small(afresh: Boolean) = files.mapNotNull { name ->
            namesFile(dir, name, afresh).held?.takeIf { it.names.size in 1..<FULL_FILE }?.let { name to it }
        }.toMap()
        if (small(afresh = false).size < SMALL_FILES) return
        val gathered = small(afresh = true)
        val name = newNamesFile(to)
        val whole = NamesFile(gathered.values.flatMap { it.names }.distinct())
        if (!writeNamesFile(dir, name, whole)) return
        if (namesFile(dir, name, afresh = true).held != whole) {
            synchronized(namesFiles) { namesFiles.remove(recordKey(dir, name)) }
            dir.findFile(name)?.deleteListed(dir) { it.deleteFile() }
            return
        }
        gathered.keys.forEach { name -> dir.findFile(name)?.deleteListed(dir) { it.deleteFile() } }
    }

    private fun newNamesFile(to: String) = "$NAMES$to.${UUID.randomUUID()}$JSON"

    override suspend fun readNames(chapters: List<TranslatedChapter>, to: String, afresh: Boolean): KeptNames? {
        val owner = chapters.firstOrNull()?.owner ?: return KeptNames()
        return locked(owner) {
            if (afresh) synchronized(absent) { absent.clear() }
            val dir = when (val found = seriesDir(owner, make = false)) {
                is Lookup.Found -> found.dir
                Lookup.Missing -> return@locked KeptNames()
                Lookup.Unknown -> return@locked null
            }
            if (afresh) forgetListing(dir)
            val listed = namesIn(dir) ?: return@locked null
            val read = listed.filter {
                isNamesFile(it) && it.startsWith("$NAMES$to.")
            }.associateWith { namesFile(dir, it) }
            val names = read.values.mapNotNull { it.held }.flatMap { it.names }
            val asked = names.flatMap { name -> name.of.map { it to (name.asked to name.at) } }
                .groupBy({ it.first }) { it.second }
            KeptNames(
                own = chapters.mapNotNull { chapter ->
                    asked[fileBase(chapter)]?.let { chapter.chapterId to KeptNames.newest(it) }
                }.toMap(),
                isWhole = read.all { (name, file) ->
                    file.held != null || (file.isCorrupt && dir.findFile(name)?.isUnchangedForADay() == true)
                },
            ) + names.map { NameAnswer(it.asked, it.answer, it.key, it.at, it.apart, it.engine) }
        }
    }

    // [held] null where it cannot be read, or, [isCorrupt], was read whole but is no names file, as one half synced is
    private class NamesRead(val held: NamesFile?, val isCorrupt: Boolean = false)

    private fun namesFile(dir: UniFile, name: String, afresh: Boolean = false): NamesRead {
        val key = recordKey(dir, name)
        if (!afresh) synchronized(namesFiles) { namesFiles[key] }?.let { return NamesRead(it) }
        val held = when (val read = readListed(dir, name, "Chapter names")) {
            is Listed.Read -> try {
                json.decodeFromString(NamesFile.serializer(), read.bytes.decodeToString())
            } catch (e: SerializationException) {
                logcat(LogPriority.WARN, e) { "A file of chapter names is corrupt" }
                return NamesRead(null, isCorrupt = true)
            }
            // Not remembered, as a later listing may show it again
            Listed.Absent -> return NamesRead(NamesFile())
            Listed.Unknown -> return NamesRead(null)
        }
        synchronized(namesFiles) { namesFiles[key] = held }
        return NamesRead(held)
    }

    private fun writeNamesFile(dir: UniFile, name: String, held: NamesFile): Boolean {
        val bytes = json.encodeToString(NamesFile.serializer(), held).toByteArray()
        if (!replaceListed(dir, name, bytes, "Chapter names")) return false
        synchronized(namesFiles) { namesFiles[recordKey(dir, name)] = held }
        return true
    }

    // Written anew only where [change] of whose names it holds changes one, read afresh as another device may have too.
    // One left with none goes only once it is written so, or a copy a kill left beside it would bring them back
    // A corrupt one is what [corrupt] answers for it
    private fun changeNames(
        dir: UniFile,
        corrupt: (String) -> Boolean,
        change: (Set<String>) -> Set<String>,
    ): Boolean {
        val files = namesIn(dir)?.filter(::isNamesFile) ?: return false
        return files.map { name ->
            val read = namesFile(dir, name, afresh = true)
            val held = read.held ?: return@map read.isCorrupt && corrupt(name)
            val left = held.names.map { it.copy(of = change(it.of)) }.filter { it.of.isNotEmpty() }
            when {
                left == held.names -> true
                !writeNamesFile(dir, name, NamesFile(left)) -> false
                left.isEmpty() -> dir.findFile(name)?.deleteListed(dir) { it.deleteFile() } == true
                else -> true
            }
        }.all { it }
    }

    // What a corrupt file held is gone for good by then. Not one changed lately, or of an unknown age, as a file still
    // syncing reads as short too
    private fun UniFile.isUnchangedForADay() = lastModified() in 1..System.currentTimeMillis() - DAY

    // Out of the way of every later delete, which would answer that something stayed for as long as it is there
    private fun setAside(dir: UniFile, name: String): Boolean {
        val file = dir.findFile(name) ?: return false
        if (!file.isUnchangedForADay()) return false
        return file.renameTo("$name$SET_ASIDE").also { forgetListing(dir) }
    }

    override suspend fun untranslatedAddresses(series: TranslatedSeries, urls: Set<String>): Set<String> =
        locked(series) {
            // A folder sync can install translations while the app is already open.
            synchronized(absent) { absent.clear() }
            val dir = when (val found = seriesDir(series, make = false)) {
                is Lookup.Found -> found.dir
                Lookup.Missing -> return@locked urls
                Lookup.Unknown -> return@locked emptySet()
            }
            forgetListing(dir)
            val occupied = mutableSetOf<String>()
            for (file in agreedFiles(dir) ?: return@locked emptySet()) {
                val name = file.name ?: return@locked emptySet()
                val base = name.substringBefore('.')
                when {
                    isFinishedFile(name) ->
                        occupied += finishedIn(dir, languageOf(name))?.keys ?: return@locked emptySet()
                    isNamesFile(name) -> {
                        val held = namesFile(dir, name, afresh = true).held ?: return@locked emptySet()
                        held.names.forEach { occupied += it.of }
                    }
                    isChapterFile(base, name) -> occupied += base.lowercase()
                }
            }
            urls.filterTo(mutableSetOf()) { hashed(it) !in occupied }
        }

    override suspend fun keepsSeries(series: TranslatedSeries): KeptSeries = locked(series) {
        when (val found = seriesDir(series, make = false)) {
            is Lookup.Found -> {
                val epochs = epochsIn(found.dir)
                when {
                    epochs == null -> KeptSeries.UNKNOWN
                    // Names were never keyed by an epoch
                    namesIn(found.dir)?.all { it.startsWith(NAMES) || isLinksFile(it) } == true -> KeptSeries.NOTHING
                    // Where its moved chapters were keyed is no epoch
                    epochs.epoch == null && epochs.chapters.isEmpty() -> KeptSeries.NO_EPOCHS
                    else -> KeptSeries.EPOCHS
                }
            }
            Lookup.Missing -> KeptSeries.NOTHING
            Lookup.Unknown -> KeptSeries.UNKNOWN
        }
    }

    override suspend fun readEpochs(series: TranslatedSeries): SeriesEpochs? = locked(series) {
        when (val found = seriesDir(series, make = false)) {
            is Lookup.Found -> epochsIn(found.dir)?.forListing(series.series)
            Lookup.Missing -> SeriesEpochs()
            Lookup.Unknown -> null
        }
    }

    // Old epochs are indexed by URL in series.json. Project them without modifying the file so
    // an undo or a displaced release can still recover its original answers.
    private suspend fun SeriesEpochs.forListing(series: EntryId): SeriesEpochs {
        if (chapters.isEmpty() && keyedAs.isEmpty() && keyedEpochs.isEmpty()) return this
        val links = activeLinks(series)
        if (links.isEmpty()) return this
        val replaced = links.keys + links.values
        fun project(held: Map<String, String>) = (held - replaced) + links.mapNotNull { (old, url) ->
            held[old]?.let { url to it }
        }
        return copy(chapters = project(chapters), keyedAs = project(keyedAs), keyedEpochs = project(keyedEpochs))
    }

    /** [dir]'s epochs, none when it keeps none or the file is corrupt, null when they could not be read. */
    private fun epochsIn(dir: UniFile): SeriesEpochs? {
        val read = when (val found = readListed(dir, EPOCHS, "A series' epochs")) {
            is Listed.Read -> found
            Listed.Absent -> return SeriesEpochs()
            Listed.Unknown -> return null
        }
        return try {
            json.decodeFromString(SeriesEpochs.serializer(), read.bytes.decodeToString())
        } catch (_: SerializationException) {
            SeriesEpochs()
        }
    }

    override suspend fun clearAll(): Boolean = withIOContext {
        val root = storageManager.getTranslationsDirectory()
        // An unlistable folder, a file that stays or a root that cannot be handed over is reported, since what is left is
        // read back once it can be
        val whole = root?.listOrNull(context)?.map { it.delete() }?.all { it } == true
        // Only once the files are gone, so nothing a list read meanwhile kept outlives the clear
        synchronized(dirs) { dirs.clear() }
        synchronized(absent) { absent.clear() }
        hiddenRoot = null
        synchronized(names) { names.clear() }
        synchronized(finishedRecords) { finishedRecords.clear() }
        synchronized(namesFiles) { namesFiles.clear() }
        finishedChanges.tryEmit(Unit)
        whole
    }

    /** By the chapters' own file names, and their marks go from every record; a list showing only names is told too. */
    override suspend fun delete(chapters: List<TranslatedChapter>): Boolean =
        perSeries(chapters, missing = true, unknown = false) { dir, own ->
            val bases = own.mapTo(mutableSetOf()) { fileBase(it) }
            val listed = dir.listOrNull(context) ?: return@perSeries false
            val whole = deleteChapterFiles(
                dir,
                listed.filter { file ->
                    file.name?.let { name -> bases.any { isChapterFile(it, name) } } == true
                },
            )
            // Each tried whatever the others came to
            // By a listing taken now, as another device may have added a file or gathered some
            forgetListing(dir)
            val unnamed = changeNames(dir, corrupt = { setAside(dir, it) }) { it - bases }
            unfinish(dir, bases) && unnamed && whole
        }.all { it }.also { finishedChanges.tryEmit(Unit) }

    // A units file after what a write left beside it, and only once all of that went: one deleted with its `.old` left
    // behind would come back as the next listing recovers it, and with it the answers Delete translation ended
    private fun deleteChapterFiles(dir: UniFile, files: List<UniFile>): Boolean {
        // A pages folder's kept listing goes whatever the delete answers, since one may delete in part
        synchronized(names) { files.forEach { names.remove(it.uri.toString()) } }
        val (pages, units) = files.partition { it.name.orEmpty().removeSuffix(CARRYING).endsWith(PAGES) }
        val pagesGone = pages.map { it.deleteListed(dir, UniFile::delete) }
        val unitsGone = units.groupBy { it.name.orEmpty().substringBefore(JSON) }.values.map { family ->
            val (whole, beside) = family.partition { it.name.orEmpty().endsWith(JSON) }
            beside.map { it.deleteListed(dir) { file -> file.deleteFile() } }.all { it } &&
                whole.map { it.deleteListed(dir) { file -> file.deleteFile() } }.all { it }
        }
        return (pagesGone + unitsGone).all { it }
    }

    override suspend fun storedKeys(chapters: List<TranslatedChapter>): Set<String> =
        perSeries(chapters, missing = emptySet(), unknown = emptySet()) { dir, own ->
            val bases = own.mapTo(mutableSetOf()) { fileBase(it) }
            val names = namesIn(dir).orEmpty().filter(::isNamesFile).flatMap {
                namesFile(dir, it).held?.names.orEmpty()
            }
            keysIn(dir) { it in bases } + names.filter { name -> name.of.any(bases::contains) }.map { it.key }
        }.flatten().toSet()

    // Every key the units files of the chapters [ofChapter] names list, in every language
    private fun keysIn(dir: UniFile, ofChapter: (String) -> Boolean): Set<String> =
        namesIn(dir).orEmpty().filter { name ->
            UNITS_FILE.matchEntire(name)?.groupValues?.get(1)?.let(ofChapter) == true && name.endsWith(JSON)
        }.flatMap { readFile(dir, it)?.keys.orEmpty() }.toSet()

    /**
     * Per pair of folders under both their locks; a series renamed whole moves its folder by one rename. False while a
     * folder cannot be read or made, so the move is carried again later; a series with no folder has nothing to carry.
     */
    override suspend fun move(moves: List<Pair<TranslatedChapter, TranslatedChapter>>): Boolean =
        moves.groupBy { (from, to) -> from.owner to to.owner }.map { (owners, pairs) ->
            val (from, to) = owners
            lockedBoth(from, to) {
                val kept = seriesDir(from, make = false)
                // A series renamed whole whose folder took its new name before a kill: its chapters' own renames go on there,
                // only where the folder found there says it is the one this rename moved, never a deleted series' left behind
                val resumed = when {
                    kept != Lookup.Missing || from.series != to.series -> null
                    else -> when (val renamed = seriesDir(to, make = false)) {
                        is Lookup.Found -> when (renamedFrom(renamed.dir)) {
                            null -> return@lockedBoth false
                            hashed(from.seriesUrl) -> renamed.dir
                            // A rename an earlier build began wrote no record: it is this one where the folder still holds the
                            // chapters under the names they had before it
                            "" -> renamed.dir.takeIf { holdsAny(it, pairs.map { (a, _) -> fileBase(a) }) }
                                ?: return@lockedBoth true
                            else -> return@lockedBoth true
                        }
                        Lookup.Unknown -> return@lockedBoth false
                        Lookup.Missing -> return@lockedBoth true
                    }
                }
                val found = when (kept) {
                    is Lookup.Found -> kept.dir
                    Lookup.Missing -> resumed ?: return@lockedBoth true
                    Lookup.Unknown -> return@lockedBoth false
                }
                var renaming = resumed != null
                val places = when {
                    lockKey(from) == lockKey(to) || resumed != null -> Places(found, found)
                    from.series == to.series && seriesDir(to, make = false) == Lookup.Missing -> {
                        renaming = true
                        renamedTo(found, from, to)?.let { Places(it, it) } ?: return@lockedBoth false
                    }
                    else -> Places(found, seriesDir(to, make = true).dir ?: return@lockedBoth false)
                }
                val bases = pairs.associate { (a, b) -> fileBase(a) to fileBase(b) }
                // Each step is tried whatever the one before answered, so a retry finds less to carry
                val files = places.moveFiles(bases)
                val finished = places.moveFinished(bases)
                val epochs = places.moveChapterEpochs(pairs)
                // A series renamed into a folder already there takes what is kept of its own texts along
                val own = if (from.series == to.series) fileBase(from.ownTexts) to fileBase(to.ownTexts) else null
                val names = places.moveNames(bases + listOfNotNull(own))
                finishedChanges.tryEmit(Unit)
                files && finished && epochs && names && (!renaming || renameEnded(places.to))
            }
        }.all { it }

    /** Whether [series] has a folder; null while that cannot be told. */
    suspend fun isKept(series: TranslatedSeries): Boolean? = locked(series) {
        when (seriesDir(series, make = false)) {
            is Lookup.Found -> true
            Lookup.Missing -> false
            Lookup.Unknown -> null
        }
    }

    /** Every device's lists of [series] read together, as this [device] sees them; null while the folder cannot tell. */
    suspend fun readLinks(series: TranslatedSeries, device: String): FileLinks? = locked(series) {
        val dir = when (val found = seriesDir(series, make = false)) {
            is Lookup.Found -> found.dir
            Lookup.Missing -> return@locked FileLinks()
            Lookup.Unknown -> return@locked null
        }
        // A sync may have brought another device's
        forgetListing(dir)
        linksIn(dir, device)
    }

    /**
     * Writes what [entries] makes of the lists of [series] as this [device]'s own, each entry later than any listed
     * whatever this device's clock says. True once the folder says so.
     */
    suspend fun keepLinks(
        series: TranslatedSeries,
        device: String,
        now: Long,
        entries: (FileLinks) -> Map<String, FileLink>,
    ): Boolean = locked(series) {
        val dir = when (val found = seriesDir(series, make = false)) {
            is Lookup.Found -> found.dir
            Lookup.Missing -> return@locked true
            Lookup.Unknown -> return@locked false
        }
        val listed = linksIn(dir, device) ?: return@locked false
        val new = entries(listed)
        if (new.isEmpty()) return@locked true
        val at = maxOf(now, listed.newest + 1)
        val file = LinksFile(listed.own + new.mapValues { it.value.copy(at = at) })
        replaceListed(
            dir,
            linksName(device),
            json.encodeToString(LinksFile.serializer(), file).toByteArray(),
            "Whose files",
        )
    }

    // Null while one cannot be read, or is cut short and may still be syncing
    private fun linksIn(dir: UniFile, device: String): FileLinks? {
        val files = (namesIn(dir) ?: return null).filter(::isLinksFile).associateWith { name ->
            when (val read = readListed(dir, name, "Whose files")) {
                is Listed.Read -> try {
                    json.decodeFromString(LinksFile.serializer(), read.bytes.decodeToString()).links
                } catch (_: SerializationException) {
                    if (!read.file.isUnchangedForADay()) return null
                    emptyMap()
                }
                Listed.Absent -> emptyMap()
                Listed.Unknown -> return null
            }
        }
        return FileLinks.of(files, own = linksName(device))
    }

    @Serializable
    private class LinksFile(val links: Map<String, FileLink> = emptyMap())

    // The address hash a rename of [dir] began from, empty for none, null while it cannot be read
    private fun renamedFrom(dir: UniFile): String? =
        when (val read = readListed(dir, RENAMED_FROM, "A series' rename")) {
            is Listed.Read -> read.bytes.decodeToString()
            Listed.Absent -> ""
            Listed.Unknown -> null
        }

    private fun holdsAny(dir: UniFile, bases: List<String>): Boolean =
        namesIn(dir).orEmpty().any { name -> bases.any { isChapterFile(it, name) } }

    // True once [dir] no longer says a rename of it is under way
    private fun renameEnded(dir: UniFile): Boolean {
        if (RENAMED_FROM !in (namesIn(dir) ?: return false)) return true
        return dir.findFile(RENAMED_FROM)?.deleteListed(dir) { it.deleteFile() } == true
    }

    private suspend fun <T> lockedBoth(a: TranslatedSeries, b: TranslatedSeries, block: suspend () -> T): T {
        val (first, second) = listOf(a, b).sortedBy(::lockKey)
        return if (lockKey(first) == lockKey(second)) locked(first, block) else locked(first) { locked(second, block) }
    }

    // Every kept listing and lookup is forgotten, since each is keyed by a folder's own address, which this changes. The
    // folder says first which address it is renamed from, so a replay after a kill knows it as this rename's
    private fun renamedTo(dir: UniFile, from: TranslatedSeries, to: TranslatedSeries): UniFile? {
        if (!replaceListed(dir, RENAMED_FROM, hashed(from.seriesUrl).toByteArray(), "A series' rename")) return null
        if (!dir.rename(hashed(to.seriesUrl))) return null
        synchronized(dirs) { dirs.clear() }
        synchronized(absent) { absent.clear() }
        synchronized(names) { names.clear() }
        synchronized(finishedRecords) { finishedRecords.clear() }
        synchronized(namesFiles) { namesFiles.clear() }
        return seriesDir(to, make = false).dir
    }

    /** The folder a move's chapters are kept in and the one they go to, the same one for a move within a series. */
    private inner class Places(val from: UniFile, val to: UniFile) {
        private val same = from === to

        // A name the new place already holds (a run wrote there before a replay) takes what it lacks of the old one,
        // so nothing kept on either side is lost; false while a listing cannot be read or a file did not land, so the
        // carry is kept and tried again
        fun moveFiles(bases: Map<String, String>): Boolean {
            val taken = namesIn(to) ?: return false
            val listed = agreedFiles(from) ?: return false
            var whole = true
            listed.forEach { file ->
                val name = file.name ?: return@forEach
                // By the hash a chapter's names start with, so a long series costs one lookup per file
                val fromBase = name.substringBefore('.').takeIf { isChapterFile(it, name) } ?: return@forEach
                val toBase = bases[fromBase] ?: return@forEach
                val moved = toBase + name.removePrefix(fromBase)
                if (name.endsWith(CARRYING)) return@forEach
                if ((same && moved == name) || (moved in taken && !mergeable(file, name))) return@forEach
                synchronized(names) { names.remove(file.uri.toString()) }
                val done = when {
                    moved in taken -> runCatching { merged(file, name, moved) }
                        .onFailure { logcat(LogPriority.ERROR, it) { "A chapter's translation could not be merged" } }
                        .getOrDefault(false)
                    same -> file.rename(moved)
                    else -> runCatching { landed(to, file, moved) }
                        .onFailure { logcat(LogPriority.ERROR, it) { "A chapter's translation could not be moved" } }
                        .getOrNull()?.let { file.retireMoved(it) } != null
                }
                if (done) {
                    namesIn(from)?.remove(name)
                    taken += moved
                } else {
                    whole = false
                }
            }
            // What was refused may be a name a listing left out, so the next try reads both folders afresh
            if (!whole) listOf(from, to).forEach(::forgetListing)
            return whole
        }

        // [file] copied under a landing name and renamed into place, so a kill mid-copy never leaves a cut-off file under the
        // name a replay takes for carried; one such a kill left is cleared first. Never the in-flight name, which a lookup
        // recovers as a rename the kill cut off, so a page kept meanwhile would adopt the cut-off copy
        private fun landed(to: UniFile, file: UniFile, name: String): UniFile {
            val landing = name + CARRYING
            to.findFile(landing)?.let { check(it.deleteTree()) { "A copy cut off could not be cleared" } }
            val pages = if (file.isDirectory) namesIn(file) ?: error("$name cannot be listed") else emptySet()
            val copy = to.copyVerified(context, file, landing)
            val copied = if (file.isDirectory) copy.list(context).mapNotNullTo(HashSet()) { it.name } else emptySet()
            check(pages.all { it in copied || it.startsWith('.') }) { "A page was left out of a copy" }
            check(copy.rename(name)) { "A copy could not take its name" }
            return to.findFile(name) ?: error("A copy is gone after taking its name")
        }

        // [file], at [name] here, into [moved], which the new place already holds: a units file's entries the new one lacks
        // (its own win, being newer), a pages folder's files the new one lacks; then [file] goes. Only those two
        // ([mergeable]): any other leftover of a write is left where it was
        private fun merged(file: UniFile, name: String, moved: String): Boolean = when {
            file.isDirectory -> {
                val there = to.findFile(moved)?.takeIf { it.isDirectory } ?: error("$moved is no pages folder")
                val held = namesIn(there) ?: error("$moved cannot be listed")
                val pages = agreedFiles(file) ?: error("$name cannot be listed")
                pages.forEach { page ->
                    val pageName = page.name?.takeIf { it !in held && !it.startsWith('.') && !it.endsWith(CARRYING) }
                        ?: return@forEach
                    val _ = landed(there, page, pageName)
                    held += pageName
                }
                synchronized(names) { names.remove(file.uri.toString()) }
                file.deleteTree()
            }
            else -> {
                val old = readFile(from, name) ?: error("$name cannot be read")
                val kept = readFile(to, moved) ?: error("$moved cannot be read")
                val bytes = json.encodeToString(ChapterFile.serializer(), ChapterFile(old + kept)).toByteArray()
                (kept.keys.containsAll(old.keys) || replaceListed(to, moved, bytes, "A chapter's translation")) &&
                    file.delete().also { if (it) namesIn(from)?.remove(name) }
            }
        }

        private fun mergeable(file: UniFile, name: String) =
            file.isDirectory || (UNITS_FILE.matches(name) && name.endsWith(JSON))

        fun moveFinished(bases: Map<String, String>): Boolean {
            val languages = namesIn(from)?.filter(::isFinishedFile)?.map(::languageOf) ?: return false
            return languages.map { language ->
                val held = finishedIn(from, language) ?: return@map false
                val moving = bases.mapNotNull { (old, new) -> held[old]?.let { new to it } }.toMap()
                if (moving.isEmpty()) return@map true
                val left = held - bases.keys
                if (same) return@map writeFinished(from, language, moving + left)
                val there = finishedIn(to, language) ?: return@map false
                writeFinished(to, language, moving + there) && writeFinished(from, language, left)
            }.all { it }
        }

        // Within a folder a place another chapter leaves as this one takes it keeps both, so a carry replayed after a kill
        // still finds each chapter's own there. A corrupt file is passed over, or it would keep the carry waiting for good
        fun moveNames(bases: Map<String, String>): Boolean {
            val taken = bases.values.toSet()
            if (same) {
                return changeNames(from, corrupt = { true }) { of ->
                    of.flatMapTo(HashSet()) { listOfNotNull(bases[it], it.takeIf { it !in bases || it in taken }) }
                }
            }
            val files = namesIn(from)?.filter(::isNamesFile) ?: return false
            return files.map { name ->
                val read = namesFile(from, name, afresh = true)
                val held = read.held ?: return@map read.isCorrupt
                val moving = held.names.map { kept -> kept.copy(of = kept.of.mapNotNullTo(HashSet(), bases::get)) }
                    .filter { it.of.isNotEmpty() }
                if (moving.isEmpty()) return@map true
                val there = namesFile(to, name, afresh = true).held ?: return@map false
                writeNamesFile(to, name, NamesFile((there.names + moving).distinct()))
            }.all { it } && changeNames(from, corrupt = { true }) { it - bases.keys }
        }

        // The folder's copy of each chapter's own epoch and of where it was keyed, which the move's transaction already
        // moved or recorded in the database: a chapter leaving its series stays keyed by the address it first left
        fun moveChapterEpochs(moves: List<Pair<TranslatedChapter, TranslatedChapter>>): Boolean {
            val held = epochsIn(from) ?: return false
            val urls = moves.associate { (a, b) -> a.chapterUrl to b.chapterUrl }
            val moving = urls.mapNotNull { (old, new) -> held.chapters[old]?.let { new to it } }.toMap()
            val keyed = moves.mapNotNull { (a, b) ->
                (held.keyedAs[a.chapterUrl] ?: a.seriesUrl.takeIf { it != b.seriesUrl })?.let { b.chapterUrl to it }
            }.toMap()
            // With the epoch composed where it was keyed, since the new series' epochs key none of its old answers
            val keyedEpochs = moves.mapNotNull { (a, b) ->
                (
                    held.keyedEpochs[a.chapterUrl] ?: EntryTranslationSettingsRepository.legacyEpochOf(
                        held.epoch,
                        held.chapters[a.chapterUrl],
                    ).takeIf { a.seriesUrl != b.seriesUrl }
                    )?.let { b.chapterUrl to it }
            }.toMap()
            if (moving.isEmpty() && keyed.isEmpty() && keyedEpochs.isEmpty()) return true
            val left = held.copy(
                chapters = held.chapters - urls.keys,
                keyedAs = held.keyedAs - urls.keys,
                keyedEpochs = held.keyedEpochs - urls.keys,
            )
            if (same) {
                return writeEpochs(
                    from,
                    left.copy(
                        chapters = moving + left.chapters,
                        keyedAs = keyed + left.keyedAs,
                        keyedEpochs = keyedEpochs + left.keyedEpochs,
                    ),
                )
            }
            val there = epochsIn(to) ?: return false
            // What the new place already records stays, as the database keeps its own
            val arrived = there.copy(
                chapters = moving + there.chapters,
                keyedAs = keyed + there.keyedAs,
                keyedEpochs = keyedEpochs + there.keyedEpochs,
            )
            return writeEpochs(to, arrived) && writeEpochs(from, left)
        }
    }

    private fun writeEpochs(dir: UniFile, epochs: SeriesEpochs): Boolean {
        val bytes = json.encodeToString(SeriesEpochs.serializer(), epochs).toByteArray()
        return replaceListed(dir, EPOCHS, bytes, "A series' epochs")
    }

    // A whole set at once, since each record write lists the folder over SAF again; false when a mark may remain
    private fun unfinish(dir: UniFile, bases: Set<String>): Boolean {
        val languages = namesIn(dir)?.filter(::isFinishedFile)?.map(::languageOf) ?: return false
        return languages.map { to ->
            val held = finishedIn(dir, to) ?: return@map false
            bases.none { it in held } || writeFinished(dir, to, held - bases)
        }.all { it }
    }

    /**
     * [block] once per series of [chapters], under its lock, over its folder; [missing] where it has none, [unknown]
     * where it cannot be told.
     */
    private suspend fun <T> perSeries(
        chapters: List<TranslatedChapter>,
        missing: T,
        unknown: T,
        block: suspend (UniFile, List<TranslatedChapter>) -> T,
    ): List<T> = chapters.groupBy { lockKey(it.owner) }.values.map { own ->
        locked(own.first().owner) {
            when (val found = seriesDir(own.first().owner, make = false)) {
                is Lookup.Found -> block(found.dir, own)
                Lookup.Missing -> missing
                Lookup.Unknown -> unknown
            }
        }
    }

    private suspend fun <T> locked(series: TranslatedSeries, block: suspend () -> T): T {
        val lock = synchronized(locks) { locks.getOrPut(lockKey(series), ::Mutex) }
        return lock.withLock { withIOContext { block() } }
    }

    private fun lockKey(series: TranslatedSeries) =
        listOf(series.series.storedType, series.source, series.seriesUrl).joinToString("\u0000")

    private fun recordKey(dir: UniFile, to: String) = "${dir.uri}\u0000$to"

    /** [dir]'s record of chapters finished in [to], empty when there is none, null when it could not be read. */
    private fun finishedIn(dir: UniFile, to: String): Map<String, String>? {
        synchronized(finishedRecords) { finishedRecords[recordKey(dir, to)] }?.let { return it }
        val held = when (val read = readListed(dir, finishedName(to), "A record of finished translations")) {
            // Only a record: one read whole but corrupt is written afresh as chapters finish again
            is Listed.Read -> try {
                json.decodeFromString(FinishedFile.serializer(), read.bytes.decodeToString()).chapters
            } catch (_: SerializationException) {
                emptyMap()
            }
            Listed.Absent -> emptyMap()
            Listed.Unknown -> return null
        }
        synchronized(finishedRecords) { finishedRecords[recordKey(dir, to)] = held }
        return held
    }

    // True once the folder holds [held]
    private fun writeFinished(dir: UniFile, to: String, held: Map<String, String>): Boolean {
        val bytes = json.encodeToString(FinishedFile.serializer(), FinishedFile(held)).toByteArray()
        if (!replaceListed(dir, finishedName(to), bytes, "A record of finished translations")) return false
        synchronized(finishedRecords) { finishedRecords[recordKey(dir, to)] = held }
        finishedChanges.tryEmit(Unit)
        return true
    }

    private suspend fun fileName(chapter: TranslatedChapter, to: String) = fileBase(chapter) + ".$to.json"

    private suspend fun pagesName(chapter: TranslatedChapter, to: String) = fileBase(chapter) + ".$to$PAGES"

    private fun pageName(index: Int, key: String) = "$index.$key$PAGE"

    // Never matched by a page's own prefix, so a page and its record each replace only their own kind
    private fun recordName(index: Int, key: String) = "$RECORD$index.$key$JSON"

    // A remote release keeps all languages, pages, names and finished marks under one stable
    // address. Series texts and local file moves use synthetic chapter ids and their own paths.
    private suspend fun fileBase(chapter: TranslatedChapter): String {
        val saved = if (chapter.chapterId > 0) addresses()[chapter.cached] else null
        return hashed(saved ?: chapter.chapterUrl)
    }

    // Folders found, by root and then type, source and address, kept so a lookup lists each level once per run
    private val dirs = mutableMapOf<String, UniFile>()

    // Series folders a listing proved missing, by the same key: this app makes every one, and a write makes it whatever
    // this says, so a chapter's pages cost no listing each
    private val absent = mutableSetOf<String>()

    // The root known to hold a .nomedia, so kept pages stay out of gallery apps at one lookup per root and clear
    @Volatile private var hiddenRoot: String? = null

    /** Where a folder stands: found, shown missing by a listing proven whole, or unknown while it cannot be read. */
    private sealed interface Lookup {
        data class Found(val dir: UniFile) : Lookup

        data object Missing : Lookup

        data object Unknown : Lookup
    }

    private val Lookup.dir get() = (this as? Lookup.Found)?.dir

    // A root the storage manager cannot hand over is unknown too: it answers null while a folder still loads
    private fun seriesDir(owner: TranslatedSeries, make: Boolean): Lookup {
        val root = storageManager.getTranslationsDirectory() ?: return Lookup.Unknown
        if (make && hiddenRoot != root.uri.toString()) {
            try {
                DiskUtil.createNoMediaFile(root, context)
                hiddenRoot = root.uri.toString()
            } catch (e: Exception) {
                logcat(LogPriority.WARN, e) { "The translations folder could not be hidden from gallery apps" }
            }
        }
        val path = listOf(
            owner.series.storedType.name.lowercase(),
            DiskUtil.buildValidFilename(owner.source),
            hashed(owner.seriesUrl),
        )
        val key = (listOf(root.uri.toString()) + path).joinToString("\u0000")
        synchronized(dirs) { dirs[key] }?.takeIf { it.exists() }?.let { return Lookup.Found(it) }
        if (!make && synchronized(absent) { key in absent }) return Lookup.Missing
        var dir = root
        for (name in path) {
            dir = when (val child = childOf(dir, name)) {
                is Lookup.Found -> child.dir
                Lookup.Missing -> if (make) {
                    val folder = dir.findOrMakeFolder(context, name) ?: return Lookup.Unknown
                    // A chapter may have changed its link before the series had a folder to say so in
                    if (name == path.last()) made(owner)
                    folder
                } else {
                    synchronized(absent) { absent += key }
                    return child
                }
                Lookup.Unknown -> return child
            }
        }
        synchronized(dirs) { dirs[key] = dir }
        synchronized(absent) { absent -= key }
        return Lookup.Found(dir)
    }

    // Off [dir]'s kept listing once [delete] removes it, by the name read first: a deleted document has none, and a
    // listing still naming it answers the next lookup as unreadable
    private fun UniFile.deleteListed(dir: UniFile, delete: (UniFile) -> Boolean): Boolean {
        val name = name
        return delete(this).also { if (it && name != null) namesIn(dir)?.remove(name) }
    }

    // [name] in [dir] by its kept listing; listed but not found now is unknown, and listed afresh next time
    private fun listedChild(dir: UniFile, name: String): Lookup {
        val listed = namesIn(dir) ?: return Lookup.Unknown
        val spelled = listed.firstOrNull { it.equals(name, ignoreCase = true) } ?: return Lookup.Missing
        return dir.findFile(spelled)?.let { Lookup.Found(it) } ?: run {
            forgetListing(dir)
            Lookup.Unknown
        }
    }

    private sealed interface Listed {
        class Read(val file: UniFile, val bytes: ByteArray) : Listed

        data object Absent : Listed

        data object Unknown : Listed
    }

    // [name] in [dir] read whole by its kept listing; listed but gone or failing to read is unknown, never absent, so a
    // write never replaces a file it could not see
    private fun readListed(dir: UniFile, name: String, what: String): Listed {
        val file = when (val found = listedChild(dir, name)) {
            is Lookup.Found -> found.dir
            Lookup.Missing -> return Listed.Absent
            Lookup.Unknown -> return Listed.Unknown
        }
        return try {
            Listed.Read(file, file.openInputStream().use { it.readBytes() })
        } catch (e: Exception) {
            logcat(LogPriority.WARN, e) { "$what could not be read" }
            Listed.Unknown
        }
    }

    // [name] in [dir] replaced by [bytes] and kept listed; false, logged, when the write failed. A page checks its
    // written length, the rest do not, since a provider still uploading may answer a length of 0. The rest were merged
    // from what the kept listing shows, so a file it does not show is never replaced, as nothing of it is in [bytes];
    // a page's name says all it holds
    private fun replaceListed(
        dir: UniFile,
        name: String,
        bytes: ByteArray,
        what: String,
        isPage: Boolean = false,
    ): Boolean = try {
        val mayReplace = isPage || name in (namesIn(dir) ?: return false)
        dir.replace(context, name, bytes.size.toLong().takeIf { isPage }, mayReplace) { it.write(bytes) }
        namesIn(dir)?.add(name)
        true
    } catch (e: Exception) {
        logcat(LogPriority.ERROR, e) { "$what could not be written to the storage folder" }
        forgetListing(dir)
        false
    }

    // A lookup that finds is believed; a miss is checked against a listing proven whole, since a picked folder answers a
    // failed query as absent
    private fun childOf(parent: UniFile, name: String): Lookup {
        parent.findFile(name)?.let { return Lookup.Found(it) }
        val listed = parent.listOrNull(context) ?: return Lookup.Unknown
        return listed.firstOrNull { it.name.equals(name, ignoreCase = true) }?.let { Lookup.Found(it) }
            ?: Lookup.Missing
    }

    // Null while the folder cannot be listed, a provider still loading say, and then nothing is kept: a listing read as
    // empty would let a write replace a file it never saw
    // A file a write killed between its two renames left set aside is recovered as the folder is first listed
    private fun namesIn(dir: UniFile): MutableSet<String>? = synchronized(names) {
        names[dir.uri.toString()]
            ?: dir.listOrNull(context)?.let(::recoverSetAside)?.mapNotNullTo(TreeSet(String.CASE_INSENSITIVE_ORDER)) {
                it.name
            }?.also { names[dir.uri.toString()] = it }
    }

    // With the finished records read by it, or one read as none would outlive the listing that missed it
    private fun forgetListing(dir: UniFile) {
        synchronized(names) { names.remove(dir.uri.toString()) }
        synchronized(finishedRecords) { finishedRecords.keys.removeAll { it.startsWith(recordKey(dir, "")) } }
    }

    // [dir]'s files, null and its listing forgotten where the kept one and one read now differ in what a carry takes: a
    // provider can leave a file out of a listing it proves whole, and a carry that never saw it would end without it
    private fun agreedFiles(dir: UniFile): List<UniFile>? {
        val kept = namesIn(dir) ?: return null
        val listed = dir.listOrNull(context) ?: return null
        fun carried(all: Collection<String>) = all.filterTo(HashSet()) { name -> CARRIED.any(name::endsWith) }
        if (carried(listed.mapNotNull { it.name }) == carried(kept)) return listed
        forgetListing(dir)
        return null
    }

    /** The file's units, empty when there is none, null when there is one that could not be read. */
    private fun readFile(dir: UniFile, name: String): Map<String, String>? {
        val read = when (val found = readListed(dir, name, "A chapter's translation file")) {
            is Listed.Read -> found
            Listed.Absent -> return emptyMap()
            Listed.Unknown -> return null
        }
        val file = read.file
        return try {
            json.decodeFromString(ChapterFile.serializer(), read.bytes.decodeToString()).units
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
        private const val HASH_LENGTH = 16
        private const val PAGES = ".pages"

        // What a carry copies a file or pages folder under until it is whole
        private const val CARRYING = ".carrying"
        private const val PAGE = ".webp"
        private const val RECORD = "read."

        // After the key, so the page's own prefix still matches it and a page kept whole takes it away
        private const val UNFINISHED = ".unfinished"

        // Never a chapter's file, which is named by a hash
        private const val FINISHED = "finished."
        private const val EPOCHS = "series.json"

        // By their language and an id no other device's can be
        private const val NAMES = "names."
        private const val SMALL_FILES = 20

        // Whose files are whose, by the device that writes it
        private const val LINKS = "links."
        private const val DAY = 24 * 60 * 60 * 1000L
        private const val FULL_FILE = 100

        // What a series folder renamed whole holds until its chapters are renamed too: the address it was renamed from
        private const val RENAMED_FROM = "renamed-from"
        private const val JSON = ".json"

        // What a series folder or a pages folder holds for good, as opposed to what a write left beside it
        private val CARRIED = listOf(JSON, PAGES, PAGE)

        private fun hashed(address: String) = Hash.sha256(address).take(HASH_LENGTH)

        private fun finishedName(to: String) = "$FINISHED$to$JSON"

        private fun isFinishedFile(name: String) = name.startsWith(FINISHED) && name.endsWith(JSON)

        private fun isNamesFile(name: String) = name.startsWith(NAMES) && name.endsWith(JSON)

        private fun isLinksFile(name: String) = name.startsWith(LINKS) && name.endsWith(JSON)

        private fun linksName(device: String) = "$LINKS$device$JSON"

        private fun languageOf(finishedName: String) = finishedName.removePrefix(FINISHED).removeSuffix(JSON)

        /**
         * Whether [name] is one of the files of the chapter whose names start [base]: its file in a language, its folder
         * of processed pages, or what a write left beside its file (in flight, the copy stepping aside, one set aside
         * unreadable), or a carry's copy a kill cut off. Another chapter's name that merely starts the same, `Chapter 1.5`
         * beside `Chapter 1`, is not.
         */
        fun isChapterFile(base: String, name: String): Boolean =
            name.startsWith("$base.") && FILE_TAIL.matches(name.substring(base.length))

        private const val LANGUAGE_TAIL = """\.[A-Za-z]{2,3}(?:-[A-Za-z0-9]+)*"""

        // A chapter's units file, or what a write left beside it
        private val UNITS_TAIL = """\.json(?:$IN_FLIGHT_SUFFIX|(?: \(\d+\))?${Regex.escape(SET_ASIDE_SUFFIX)}|""" +
            """${Regex.escape(SET_ASIDE)})?"""

        private val FILE_TAIL =
            Regex("""$LANGUAGE_TAIL(?:$UNITS_TAIL|${Regex.escape(PAGES)})(?:${Regex.escape(CARRYING)})?""")

        // Any chapter's units file in a series folder, by its hashed name
        private val UNITS_FILE = Regex("""([0-9a-fA-F]{$HASH_LENGTH})$LANGUAGE_TAIL$UNITS_TAIL""")
    }
}
