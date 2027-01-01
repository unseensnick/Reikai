package reikai.data.local

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import com.hippo.unifile.UniFile
import dev.zacsweers.metro.Inject
import eu.kanade.presentation.util.formatChapterNumber
import eu.kanade.tachiyomi.data.cache.CoverCache
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.util.lang.compareToCaseInsensitiveNaturalOrder
import eu.kanade.tachiyomi.util.storage.DiskUtil
import mihon.core.archive.ArchiveReader
import mihon.core.archive.archiveReader
import mihon.domain.manga.model.toDomainManga
import mihon.domain.source.interactor.UpdateMangaFromRemote
import nl.adaptivity.xmlutil.serialization.XML
import okio.ByteString
import okio.HashingSource
import okio.blackholeSink
import okio.buffer
import okio.source
import reikai.data.novel.NovelChapterSyncRules
import reikai.data.novel.insertOpenedNovel
import reikai.data.novel.refreshNovelFromSource
import reikai.domain.chapter.ChapterCopyMarkRepository
import reikai.domain.chapter.ChapterNumberOverrideRepository
import reikai.domain.chapter.LocalChapterTombstones
import reikai.domain.entry.EntryId
import reikai.domain.library.StoredType
import reikai.domain.local.LocalFileJournal
import reikai.domain.local.LocalFileJournalPlan
import reikai.domain.local.LocalGroups
import reikai.domain.local.LocalSeriesLocks
import reikai.domain.local.LocalVolumeOwnerRepository
import reikai.domain.local.VolumeOwner
import reikai.domain.merge.ReconcileMergedChapters
import reikai.domain.novel.NovelChapterRepository
import reikai.domain.novel.NovelRepository
import reikai.novel.download.NovelDownloadManager
import reikai.novel.host.NovelItem
import reikai.novel.local.LocalNovelSource
import reikai.novel.local.epub.EpubArchive
import reikai.novel.local.epub.EpubBook
import reikai.novel.local.epub.EpubException
import reikai.novel.local.inVolumeOrder
import reikai.presentation.browse.AddOutcome
import reikai.presentation.browse.MangaLibraryAdder
import reikai.presentation.novel.browse.NovelLibraryAdder
import reikai.storage.FolderUnreadableException
import reikai.storage.createNew
import reikai.storage.deleteIfEmpty
import reikai.storage.freeName
import reikai.storage.list
import reikai.storage.listOrNull
import reikai.storage.replace
import reikai.storage.replaceFile
import reikai.storage.writeInFlight
import reikai.util.runCatchingCancellable
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.core.common.util.system.ImageUtil
import tachiyomi.core.metadata.comicinfo.COMIC_INFO_FILE
import tachiyomi.core.metadata.comicinfo.ComicInfo
import tachiyomi.core.metadata.comicinfo.decodeComicInfo
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.manga.interactor.NetworkToLocalManga
import tachiyomi.domain.storage.service.StorageManager
import tachiyomi.i18n.MR
import tachiyomi.source.local.LocalSource
import tachiyomi.source.local.io.Archive
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/**
 * One file the user picked, as the system names it; [size] is -1 when the provider does not say. [seriesIndex]
 * is the volume number a book states, which names its copy.
 */
data class ImportFile(
    val uri: Uri,
    val name: String,
    val size: Long,
    val seriesIndex: Double? = null,
    /** Which book this is whatever its version ([bookIdentity]), null for a comic or a book naming none. */
    val identity: String? = null,
)

/** Which [names] a choice would replace, the ones held in the series; none for any other choice. */
internal fun DuplicateChoice?.replaces(names: Map<Uri, String>): List<String> =
    if (this == DuplicateChoice.Replace) names.values.distinct() else emptyList()

/** What an import does with a file the series it joins already holds. */
enum class DuplicateChoice { Replace, KeepBoth, Skip }

/**
 * One series an import will create or add to: [files] in the order they become volumes or chapters, the
 * [type] it imports as, and [cover] for the preview. [canBeEitherType] marks an EPUB, which can be a novel
 * or, laid out as fixed pages, a comic. [existing] is the folder of a series already there that it joins,
 * unless the user made it [separate]; [duplicates] are its files that folder already holds byte for byte (by the
 * name held there), which [onDuplicate] decides about; [newerCopies] are other versions of books there (by name), for [onNewerCopy].
 * Nothing joins or replaces without the preview showing it.
 */
data class ImportGroup(
    val key: String,
    val type: StoredType,
    val title: String,
    val author: String?,
    val cover: ByteArray?,
    val files: List<ImportFile>,
    val canBeEitherType: Boolean,
    val existing: String? = null,
    val separate: Boolean = false,
    val duplicates: Map<Uri, String> = emptyMap(),
    val onDuplicate: DuplicateChoice = DuplicateChoice.KeepBoth,
    val newerCopies: Map<Uri, String> = emptyMap(),
    val onNewerCopy: DuplicateChoice? = null,
    /** The series a file copied into [existing] lists under: its own, or the series that holds the folder. */
    val listsUnder: String? = null,
) {
    /** The folder of the series this group goes into, when it joins one already there. */
    val joins: String? get() = existing?.takeUnless { separate }

    /** Whether the import waits on the user to say what to do with a newer copy of a book already there. */
    val asksAboutNewerCopies: Boolean get() = joins != null && newerCopies.isNotEmpty() && onNewerCopy == null
}

/**
 * Which book an EPUB is, whatever its version: its identifier and the place it gives itself in a series, since
 * one novel exported in runs gives every run the same identifier.
 */
internal fun bookIdentity(identifier: String?, seriesIndex: Double?): String? =
    identifier?.let { "$it#${seriesIndex ?: ""}" }

/**
 * Each of [files] that is another version of a book the folder holds, by that book's name: the same identity at
 * different contents, an exact copy being one of [duplicates] already. [held] is the folder's books by identity.
 */
internal fun newerCopiesOf(
    files: List<ImportFile>,
    held: Map<String, String>,
    duplicates: Map<Uri, String>,
): Map<Uri, String> =
    files.filter { it.uri !in duplicates }
        .mapNotNull { file -> file.identity?.let(held::get)?.let { file.uri to it } }
        .toMap()

/** A file or series an import had to skip, and why; [uri] is the file's, null for a whole series. */
data class ImportProblem(val name: String, val reason: Reason, val uri: Uri? = null) {
    enum class Reason { Unreadable, Protected, Unsupported, NoStorage, CopyFailed, AddFailed, StoreFailed }
}

/** What an import did: the series it touched, by [ImportedSeries.type], and what it had to skip. */
data class ImportResult(val series: List<ImportedSeries>, val problems: List<ImportProblem>)

/**
 * A series an import touched. [key] is its group's, unique where two renamed groups can share a [path]. [entry] is
 * the row its details page opens, null when it could not be stored or added, which the import reports as a problem.
 */
data class ImportedSeries(
    val key: String,
    val type: StoredType,
    val title: String,
    val path: String,
    val entry: EntryId?,
)

/**
 * Copies books and archives the user picked into the local source folders, `localnovels` for novels and
 * `local` for manga, a folder per series, and adds them to the library through each type's own batch add.
 * The files are copied, not linked, since a picked document's permission does not outlive the app.
 */
@Inject
class LocalImport(
    private val context: Context,
    private val storageManager: StorageManager,
    private val localNovels: LocalNovelSource,
    private val novelRepository: NovelRepository,
    private val novelChapterRepository: NovelChapterRepository,
    private val libraryPreferences: LibraryPreferences,
    private val syncRules: NovelChapterSyncRules,
    private val journal: LocalFileJournal,
    private val novelAdder: NovelLibraryAdder,
    private val mangaAdder: MangaLibraryAdder,
    private val networkToLocalManga: NetworkToLocalManga,
    private val updateMangaFromRemote: UpdateMangaFromRemote,
    private val seriesLocks: LocalSeriesLocks,
    private val organizer: LocalOrganizer,
    private val owners: LocalVolumeOwnerRepository,
    private val xml: XML,
    private val coverCache: CoverCache,
    private val novelDownloadManager: () -> NovelDownloadManager,
    private val reconcileMergedChapters: ReconcileMergedChapters,
) {

    /** Reads each of [uris] and groups them into series; a file that cannot be read is a problem, not a group. */
    suspend fun preview(uris: List<Uri>): Pair<List<ImportGroup>, List<ImportProblem>> = withIOContext {
        val problems = mutableListOf<ImportProblem>()
        val read = uris.distinct().mapNotNull { uri ->
            val file = context.contentResolver.describe(uri)
            runCatching { readFile(file) }
                .onFailure { problems += ImportProblem(file.name, readFailure(it), uri) }
                .getOrNull()
        }
        val (groups, unread) = inspectAll(groupSeries(read))
        groups to problems + unread
    }

    /** Each of [groups] by [inspect], or a storage problem for one whose local folders could not be read whole. */
    internal suspend fun inspectAll(groups: List<ImportGroup>): Pair<List<ImportGroup>, List<ImportProblem>> {
        val problems = mutableListOf<ImportProblem>()
        // Each root listed once for the batch, since every entry's folder test is a query of its own.
        val roots = HashMap<StoredType, List<UniFile>>()
        val inspected = groups.mapNotNull { group ->
            try {
                inspectIn(group) { root -> roots.getOrPut(group.type) { root.list(context) } }
            } catch (e: FolderUnreadableException) {
                problems += ImportProblem(group.title, ImportProblem.Reason.NoStorage)
                null
            }
        }
        return inspected to problems
    }

    /**
     * [group] with the series already there that it joins: [target]'s folder when the user picked one, else
     * the folder its title matches the way a batch groups its files. Its files that folder already holds, by
     * their contents, are its duplicates, and its books that are another version of one there are its newer copies. Throws
     * [FolderUnreadableException] when the root or that folder cannot be listed whole, since a short listing would
     * show a new series where one is there, or no copy where the folder holds one.
     */
    suspend fun inspect(group: ImportGroup, target: String? = null): ImportGroup = inspectIn(group, target) {
        it.list(context)
    }

    private suspend fun inspectIn(
        group: ImportGroup,
        target: String? = null,
        listRoot: suspend (UniFile) -> List<UniFile>,
    ): ImportGroup = withIOContext {
        val root = storageManager.localRoot(group.type) ?: return@withIOContext group
        val listed = listRoot(root)
        // Only a folder takes files in: a loose book of that name is a file. The name, which the listing holds, is
        // matched first, since asking whether an entry is a folder is a query of its own.
        val folder = if (target != null) {
            listed.firstOrNull { it.name == target }?.takeIf { it.isDirectory }
        } else {
            listed.firstOrNull { groupKey(it.name.orEmpty()) == groupKey(group.title) && it.isDirectory }
        }
        val present = folder?.list(context).orEmpty().filter { it.isFile }
        val bySize = present.groupBy { it.length() }
        val duplicates = group.files.filter { it.size > 0 }.mapNotNull { file ->
            bySize[file.size]?.firstOrNull { sameContents(file, it) }?.let { file.uri to it.name.orEmpty() }
        }.toMap()
        val held = if (group.files.any { it.identity != null }) heldBooks(present) else emptyMap()
        group.copy(
            existing = folder?.name,
            duplicates = duplicates,
            newerCopies = newerCopiesOf(group.files, held, duplicates),
            onNewerCopy = group.onNewerCopy.takeIf { folder?.name == group.existing },
            listsUnder = folder?.name?.let { seriesListingNewFiles(group.type, it) },
        )
    }

    /**
     * Whether [file] and [held], of one size, hold the same bytes, since two books can share a size. False when either
     * cannot be read, which keeps both.
     */
    private fun sameContents(file: ImportFile, held: UniFile): Boolean = runCatching {
        val picked = context.contentResolver.openInputStream(file.uri) ?: return false
        picked.use { it.sha256() } == held.openInputStream().use { it.sha256() }
    }.getOrDefault(false)

    private fun InputStream.sha256(): ByteString =
        HashingSource.sha256(source()).also { it.buffer().readAll(blackholeSink()) }.hash

    /**
     * The series a file copied into [folder] lists under: the folder's own, or the series a row lends it to. A copy
     * lands among a manga folder's loose chapters, or as a book of its own, which no row names yet. Read from the
     * table each time, so the import's second read under the lock follows a combine since the preview.
     */
    private suspend fun seriesListingNewFiles(type: StoredType, folder: String): String =
        LocalGroups(owners.all(type))
            .ownerOf(folder, if (type == StoredType.MANGA) VolumeOwner.LOOSE else VolumeOwner.WHOLE)

    /** The folder's books by [bookIdentity], each read from its package; one that will not open is left out. */
    private fun heldBooks(present: List<UniFile>): Map<String, String> = present
        .filter { isEpubBook(it.name.orEmpty()) }
        .mapNotNull { file ->
            val meta = runCatching {
                file.archiveReader(context).use { EpubBook.parse(EpubArchive(it::readEntries)).metadata }
            }.getOrNull()
            meta?.let { bookIdentity(it.identifier, it.seriesIndex) }?.let { it to file.name.orEmpty() }
        }
        .toMap()

    /**
     * Copies each group into its folder and, with [addToLibrary], adds it under [categoryIds]. A series
     * folder that exists already takes the new files beside its own, so a later volume joins its series.
     */
    suspend fun import(groups: List<ImportGroup>, addToLibrary: Boolean, categoryIds: List<Long>): ImportResult =
        withIOContext {
            val problems = mutableListOf<ImportProblem>()
            val series = groups.mapNotNull { group ->
                val root = storageManager.localRoot(group.type)
                if (root == null) {
                    problems += ImportProblem(group.title, ImportProblem.Reason.NoStorage)
                    return@mapNotNull null
                }
                // A new series never lands in a folder already there, which the preview would have shown it joining,
                // nor at a name a group's rows hold, which would list it under another series or under none,
                // and one the preview showed joining a folder joins that folder or nothing: it is found in the root's
                // trusted listing, since its own query answers "absent" on a hiccup and a new folder beside it would be
                // a series the preview never showed.
                val folder = runCatchingCancellable {
                    val listed = root.list(context)
                    val joins = group.joins
                    if (joins != null) {
                        listed.firstOrNull { it.name == joins }?.takeIf { it.isDirectory }
                    } else {
                        root.createNew(
                            context,
                            freeName(
                                DiskUtil.buildValidFilename(group.title),
                                listed.mapNotNullTo(HashSet()) {
                                    it.name
                                }.apply { addAll(localNamesGrouped(group.type, owners)) },
                            ),
                            directory = true,
                        )
                    }
                }.getOrNull()
                val joined = folder.takeIf { group.joins != null }
                val path = folder?.name
                if (folder == null || path == null) {
                    problems += ImportProblem(group.title, ImportProblem.Reason.NoStorage)
                    return@mapNotNull null
                }
                // Under the series' lock from the first copy to the row sync, so a refresh of the series it joins
                // cannot list a half-copied file or a book stepping aside, nor sync a listing from before the copy.
                // The folder is made first, so the lock names the folder as storage spelled it.
                seriesLocks.withSeries(group.type, path) {
                    // Asked again under the lock a Combine also takes, which may have lent the folder since the
                    // preview; the lock covers the series it lent it to, which the add below refreshes.
                    val series = seriesListingNewFiles(group.type, path)
                    importGroup(group, folder, series, joined == null, addToLibrary, categoryIds, problems)
                }
            }
            ImportResult(series, problems)
        }

    private suspend fun importGroup(
        group: ImportGroup,
        folder: UniFile,
        series: String,
        made: Boolean,
        addToLibrary: Boolean,
        categoryIds: List<Long>,
        problems: MutableList<ImportProblem>,
    ): ImportedSeries? {
        var copied = 0
        // Trusted whole: a book missing from a short listing would have its name given to a new file, and
        // a provider hands back the existing file to write over.
        val present = folder.listOrNull(context)?.filter { it.isFile } ?: run {
            problems += ImportProblem(group.title, ImportProblem.Reason.NoStorage)
            return null
        }
        val taken = present.mapNotNull { it.name }.toMutableSet()
        var books = present.count { isEpubBook(it.name.orEmpty()) }
        // A replaced book keeps its chapters' kept reading state: a newer copy is the same book by the
        // import's own match, so a chapter back in it finds its state at its address, as after any return.
        group.files.forEach { file ->
            // Asked again of the one file the preview named, which can have changed since
            val exact = group.duplicates[file.uri]?.let { name -> present.firstOrNull { it.name == name } }
                ?.takeIf { group.onDuplicate == DuplicateChoice.KeepBoth || sameContents(file, it) }
            val older = group.newerCopies[file.uri]?.let { name -> present.firstOrNull { it.name == name } }
            val duplicate = exact ?: older
            val choice = if (exact == null && older != null) group.onNewerCopy else group.onDuplicate
            if (duplicate != null && choice == DuplicateChoice.Skip) return@forEach
            val copyName = when {
                duplicate != null && choice == DuplicateChoice.Replace -> duplicate.name.orEmpty()
                // A book takes the series and its volume, as Organize files names it; a comic keeps its name,
                // which names its chapter.
                group.type == StoredType.NOVELS -> freeName(bookName(folder.name.orEmpty(), file, ++books), taken)
                else -> freeName(file.name, taken)
            }
            runCatching {
                copy(group.type, file, folder, copyName, taken, replacing = duplicate?.takeIf { copyName == it.name })
            }
                .onSuccess { copied++ }
                .onFailure { problems += ImportProblem(file.name, ImportProblem.Reason.CopyFailed, file.uri) }
        }
        // Nothing copied, every file skipped or failed, so the series was not imported to.
        if (copied == 0) {
            if (made) {
                val _ = folder.deleteIfEmpty(context)
            }
            return null
        }
        // Stored either way, since each type's details page opens by row id; a series with no row offers no Open.
        val entryId = runCatchingCancellable { add(group.type, series, addToLibrary, categoryIds) }
            .onFailure {
                val reason = if (addToLibrary) ImportProblem.Reason.AddFailed else ImportProblem.Reason.StoreFailed
                problems += ImportProblem(group.title, reason)
            }
            .getOrNull()
        // One already there is named by the series that lists the file, the holder's where another holds the folder.
        return ImportedSeries(
            group.key,
            group.type,
            if (made) group.title else series,
            series,
            entryId?.let { EntryId.of(group.type, it) },
        )
    }

    /** Stores the series the folder [path] now holds, fills in its chapters and, with [favorite], favorites it. */
    // A local series merged with an online one is stitched again from the chapters this writes.
    private suspend fun add(type: StoredType, path: String, favorite: Boolean, categoryIds: List<Long>): Long =
        reconcileMergedChapters.afterPass { addUnreconciled(type, path, favorite, categoryIds) }

    private suspend fun addUnreconciled(
        type: StoredType,
        path: String,
        favorite: Boolean,
        categoryIds: List<Long>,
    ): Long =
        when (type) {
            StoredType.NOVELS -> {
                // A series already stored reads its details again, as manga's refresh below does, since the books
                // just copied in can change them; storing a new one only syncs its chapters.
                val stored = novelRepository.getByUrlAndSource(path, LocalNovelSource.ID)
                val (novel, item) = if (stored != null) {
                    val refreshed = refreshNovelFromSource(
                        stored,
                        localNovels,
                        novelChapterRepository,
                        novelRepository,
                        libraryPreferences,
                        syncRules,
                        coverCache,
                        novelDownloadManager(),
                        manualFetch = true,
                    ).novel
                    refreshed to NovelItem(refreshed.title, path, refreshed.thumbnailUrl)
                } else {
                    val parsed = localNovels.parseNovel(path)
                    val inserted = insertOpenedNovel(
                        parsed,
                        LocalNovelSource.ID,
                        novelRepository,
                        novelChapterRepository,
                        libraryPreferences,
                        syncRules,
                        novelDownloadManager(),
                    )
                    inserted to NovelItem(parsed.name ?: path, path, parsed.cover)
                }
                if (favorite && novelAdder.addToBatch(item, LocalNovelSource.ID, categoryIds) == AddOutcome.Failed) {
                    throw NotAddedException()
                }
                novel?.id
                    ?: novelRepository.getByUrlAndSource(path, LocalNovelSource.ID)?.id
                    ?: throw NotStoredException()
            }
            else -> {
                val stored =
                    networkToLocalManga(
                        SManga.create().apply {
                            url = path
                            title = path
                        }.toDomainManga(LocalSource.ID),
                    )
                val _ = updateMangaFromRemote(stored, fetchDetails = true, fetchChapters = true, manualFetch = true)
                    .getOrThrow()
                if (favorite && mangaAdder.addToBatch(stored.id, categoryIds) == AddOutcome.Failed) {
                    throw NotAddedException()
                }
                stored.id
            }
        }

    /** "<series> - Vol. N.epub", N the book's own number or else its place in the series. */
    private fun bookName(series: String, file: ImportFile, place: Int): String {
        val number = formatChapterNumber(file.seriesIndex ?: place.toDouble())
        return organizedBookName(series, context.stringResource(MR.strings.volume_label, number))
    }

    /**
     * Copies [file] into [folder] as [name]. Over [replacing], the copy is made beside it first and takes its
     * name only once whole, so a failed copy leaves the old file, and its chapters' read state, as it was.
     */
    private suspend fun copy(
        type: StoredType,
        file: ImportFile,
        folder: UniFile,
        name: String,
        taken: MutableSet<String>,
        replacing: UniFile? = null,
    ) {
        // Checked against the picker's size: a short copy must never replace the whole one.
        val expected = file.size.takeIf { it >= 0 }
        val write: (OutputStream) -> Unit = { out ->
            val input =
                context.contentResolver.openInputStream(file.uri) ?: throw IOException("Could not open ${file.name}")
            input.use { it.copyTo(out) }
        }
        // A new file goes in by the gateway's replace, under an in-flight name until whole, so a kill mid-copy
        // leaves no cut-off book in the series and the next import of that name clears what it left.
        if (replacing == null) {
            val _ = folder.replace(context, name, expected, write = write)
        } else {
            // A replacing one is written beside it the same way and named by the journaled swap below.
            val target = folder.writeInFlight(context, name, expected, write)
            val aside = freeName("$name.old", taken)
            // Written down first: a kill between the old file stepping aside and the copy taking its name would
            // otherwise leave the book at neither, and the next refresh would delete its chapters' read state.
            val journaled = journal.insert(
                type,
                LocalFileJournalPlan.Replace(
                    folder = folder.uri.toString(),
                    name = name,
                    aside = aside,
                    part = target.name.orEmpty(),
                    partUri = target.uri.toString(),
                    series = folder.name,
                ),
            )
            if (!replaceFile(replacing, target, name, aside)) {
                // Left at its aside name, the old book is in no listing: the row and the copy stay for the replay,
                // and the series is held until then, since an Organize would move the folder the row names.
                if (replacing.name != name) {
                    organizer.holdReplace(type, journaled, folder.name.orEmpty())
                    throw IOException("Could not replace $name, left for a repair")
                }
                journal.delete(journaled)
                target.delete()
                throw IOException("Could not replace $name")
            }
            journal.delete(journaled)
        }
    }

    /** Reads [file]; one whose provider gave no size takes the descriptor's, so a repeat import is spotted. */
    private fun readFile(file: ImportFile): ReadFile {
        val pfd =
            context.contentResolver.openFileDescriptor(file.uri, "r")
                ?: throw IOException("Could not open ${file.name}")
        if (pfd.statSize >= 0) {
            val sized = if (file.size < 0) file.copy(size = pfd.statSize) else file
            return pfd.use { ArchiveReader(it) }.use { read(sized, it) }
        }
        // A pipe has no size and cannot be mapped, so a streamed share is read from a copy in the cache.
        val spool = File.createTempFile("import", null, context.cacheDir)
        try {
            ParcelFileDescriptor.AutoCloseInputStream(pfd).use { input -> spool.outputStream().use(input::copyTo) }
            val sized = file.copy(size = spool.length())
            return ParcelFileDescriptor.open(spool, ParcelFileDescriptor.MODE_READ_ONLY)
                .use { ArchiveReader(it) }
                .use { read(sized, it) }
        } finally {
            spool.delete()
        }
    }

    private fun read(file: ImportFile, reader: ArchiveReader): ReadFile {
        val extension = file.name.substringAfterLast('.', "").lowercase()
        val stem = file.name.substringBeforeLast('.')
        val kind = kindOf(file, extension, reader)
        // Named for its kind when its name did not say, so the local source lists the copy.
        val named = when {
            kind == "epub" && extension != "epub" -> file.copy(name = "${file.name}.epub")
            kind == "comic" && !Archive.isSupported(extension) -> file.copy(name = "${file.name}.cbz")
            else -> file
        }
        return when (kind) {
            "epub" -> {
                val archive = EpubArchive(reader::readEntries)
                val book = EpubBook.parse(archive)
                val meta = book.metadata
                ReadFile(
                    file = named.copy(
                        seriesIndex = meta.seriesIndex.takeUnless { meta.isReikaiExport },
                        identity = bookIdentity(meta.identifier, meta.seriesIndex),
                    ),
                    type = if (book.isFixedLayout) StoredType.MANGA else StoredType.NOVELS,
                    series = meta.series ?: meta.title ?: stem,
                    seriesIndex = meta.seriesIndex,
                    author = meta.author,
                    cover = book.coverPath?.let { archive.read(setOf(it))[it] },
                    isEpub = true,
                )
            }
            "comic" -> {
                val comicInfo = reader.readEntries(setOf(COMIC_INFO_FILE))[COMIC_INFO_FILE]?.let(::comicInfo)
                // The first page in reading order stands in for a cover, picked as the manga local source does.
                val firstPage = reader.useEntries { entries ->
                    entries.sortedWith { a, b -> a.name.compareToCaseInsensitiveNaturalOrder(b.name) }
                        .find { it.isFile && ImageUtil.isImage(it.name) { reader.getInputStream(it.name)!! } }
                        ?.name
                }
                val series = comicInfo?.series?.value?.trim()?.ifEmpty { null }
                ReadFile(
                    file = named,
                    type = StoredType.MANGA,
                    series = series ?: seriesFromStem(stem),
                    seriesIndex = null,
                    author = comicInfo?.writer?.value?.trim(),
                    cover = firstPage?.let { reader.readEntries(setOf(it))[it] },
                    isEpub = false,
                )
            }
            else -> throw UnsupportedFileException()
        }
    }

    /** A comic's ComicInfo.xml as the local source reads it, or none for one that will not parse. */
    internal fun comicInfo(bytes: ByteArray): ComicInfo? =
        runCatching { xml.decodeComicInfo(bytes.inputStream()) }.getOrNull()

    /**
     * Which kind of file this is: by its name, else by the type its provider reports, else by what the archive
     * holds, since a file shared from a cloud drive or a chat can arrive with no extension at all.
     */
    private fun kindOf(file: ImportFile, extension: String, reader: ArchiveReader): String? {
        if (extension == "epub") return "epub"
        if (Archive.isSupported(extension)) return "comic"
        when (context.contentResolver.getType(file.uri)) {
            EPUB_TYPE -> return "epub"
            in COMIC_TYPES -> return "comic"
        }
        val names = runCatching { reader.useEntries { entries -> entries.map { it.name }.toList() } }.getOrNull()
            ?: return null
        return when {
            EpubBook.looksLikeEpub(names) -> "epub"
            names.any { ImageUtil.isImage(it) } -> "comic"
            else -> null
        }
    }

    private fun readFailure(error: Throwable): ImportProblem.Reason = when {
        error is UnsupportedFileException -> ImportProblem.Reason.Unsupported
        error is EpubException && error.kind == EpubException.Kind.Protected -> ImportProblem.Reason.Protected
        else -> ImportProblem.Reason.Unreadable
    }

    private class UnsupportedFileException : IOException()

    /** The favorite write failed without throwing, so the series is not in the library. */
    private class NotAddedException : IOException()

    /** The series was written but its row could not be read back, so there is no page to open. */
    private class NotStoredException : IOException()

    internal class ReadFile(
        val file: ImportFile,
        val type: StoredType,
        val series: String,
        val seriesIndex: Double?,
        val author: String?,
        val cover: ByteArray?,
        val isEpub: Boolean,
    )

    companion object {
        /** The file types an import picker offers, the formats the two local sources read. */
        val MIME_TYPES = arrayOf(
            "application/epub+zip",
            "application/zip",
            "application/x-cbz",
            "application/vnd.comicbook+zip",
            "application/x-cbr",
            "application/vnd.comicbook-rar",
            "application/x-rar-compressed",
            "application/vnd.rar",
            "application/x-7z-compressed",
            "application/x-cb7",
            "application/x-tar",
            "application/octet-stream",
        )

        internal const val EPUB_TYPE = "application/epub+zip"

        /** The types that name a comic archive, which a plain archive's type does not. */
        internal val COMIC_TYPES = setOf(
            "application/x-cbz",
            "application/vnd.comicbook+zip",
            "application/x-cbr",
            "application/vnd.comicbook-rar",
            "application/x-cb7",
        )

        // The marker must start a word, so the c ending "Bleach 001" stays part of the name.
        private val TRAILING_NUMBER = Regex(
            """[\s_\-.]*(?:\b(?:vol(?:ume)?|v|ch(?:apter)?|c)\.?|#)?\s*\d+(?:\.\d+)?\s*$""",
            RegexOption.IGNORE_CASE,
        )

        /** Series that differ only in case, spacing or punctuation are one series. */
        internal fun groupKey(series: String): String = series.lowercase().filter { it.isLetterOrDigit() }

        /** A comic's series from its file name: the name without a trailing volume or chapter number. */
        internal fun seriesFromStem(stem: String): String = stem.replace(TRAILING_NUMBER, "").trim().ifEmpty { stem }

        /**
         * The batch as series: files of one type whose series match by [groupKey], in volume order, each named
         * after its series, so a volume imported alone lands where its siblings do.
         */
        internal fun groupSeries(read: List<ReadFile>): List<ImportGroup> =
            read.groupBy { it.type to groupKey(it.series) }.map { (key, members) ->
                val ordered = inVolumeOrder(members, { it.file.name }) { it.seriesIndex }
                val first = ordered.first()
                ImportGroup(
                    key = "${key.first}:${key.second}",
                    type = key.first,
                    title = first.series,
                    author = first.author,
                    cover = first.cover,
                    files = ordered.map { it.file },
                    canBeEitherType = ordered.all { it.isEpub },
                )
            }
    }
}

/** Names [uri] as its provider does, made safe as a file name, since the name comes from another app. */
internal fun ContentResolver.describe(uri: Uri): ImportFile {
    var name: String? = null
    var size = -1L
    val _ = runCatching {
        query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                name = cursor.getString(0)
                if (!cursor.isNull(1)) size = cursor.getLong(1)
            }
        }
    }
    val raw = name ?: uri.lastPathSegment?.substringAfterLast('/') ?: "file"
    return ImportFile(uri, DiskUtil.buildValidFilename(raw), size)
}
