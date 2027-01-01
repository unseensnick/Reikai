package reikai.data.local

import android.content.Context
import com.hippo.unifile.UniFile
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject
import eu.kanade.tachiyomi.data.cache.CoverCache
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.util.storage.DiskUtil
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import logcat.LogPriority
import mihon.core.metro.AppCoroutineScope
import mihon.domain.manga.model.toDomainManga
import mihon.domain.source.interactor.UpdateMangaFromRemote
import reikai.data.novel.NovelChapterSyncRules
import reikai.data.novel.refreshNovelFromSource
import reikai.domain.chapter.ChapterTombstoneRepository
import reikai.domain.chapter.LocalVolume
import reikai.domain.chapter.LocalVolumeRepository
import reikai.domain.chapter.orderEnd
import reikai.domain.chapter.savedVolume
import reikai.domain.character.CarryCharacterSheet
import reikai.domain.entry.EntryId
import reikai.domain.entry.SetEntryTitle
import reikai.domain.library.EntryLibraryRemoval
import reikai.domain.library.StoredType
import reikai.domain.local.LocalChapterMoveRepository
import reikai.domain.local.LocalFileJournalPlan.FileStep
import reikai.domain.local.LocalFileJournalPlan.Organize
import reikai.domain.local.LocalFileJournalPlan.UrlRule
import reikai.domain.local.LocalGroups
import reikai.domain.local.LocalSeriesBlockedException
import reikai.domain.local.LocalSeriesLocks
import reikai.domain.local.LocalVolumeHandBack
import reikai.domain.local.VolumeOwner
import reikai.domain.local.VolumeRowMove
import reikai.domain.local.isChildName
import reikai.domain.local.localGroupKey
import reikai.domain.local.localGroupUnit
import reikai.domain.local.localShownVolumeKey
import reikai.domain.local.localVolumeKey
import reikai.domain.manga.RemoveMangaFromLibrary
import reikai.domain.merge.ReconcileMergedChapters
import reikai.domain.novel.NovelChapterRepository
import reikai.domain.novel.NovelRepository
import reikai.domain.novel.interactor.RemoveNovelsFromLibrary
import reikai.domain.novel.model.Novel
import reikai.domain.recovery.RecoveryPurge
import reikai.domain.translate.CarryTranslation
import reikai.novel.download.NovelDownloadManager
import reikai.novel.host.NovelItem
import reikai.novel.local.LocalNovelSource
import reikai.novel.source.NovelSourceManager
import reikai.presentation.browse.MangaLibraryAdder
import reikai.presentation.novel.browse.NovelLibraryAdder
import reikai.source.local.localChapterFile
import reikai.source.local.localChapterUrl
import reikai.storage.canMoveAndRename
import reikai.storage.deleteFile
import reikai.storage.deleteTree
import reikai.storage.freeName
import reikai.storage.listOrNull
import reikai.util.runCatchingCancellable
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.chapter.repository.ChapterRepository
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.manga.interactor.NetworkToLocalManga
import tachiyomi.domain.manga.repository.MangaRepository
import tachiyomi.domain.storage.service.StorageManager
import tachiyomi.source.local.LocalSource
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Instant

/** A local series a combine can take in, by its library id, title and folder (or loose book). */
data class CombinableSeries(val id: Long, val title: String, val folder: String)

/** A library row as the local layer reads it, either type: the series, its own notes, and whether it is local. */
internal data class LocalSeriesRow(val series: CombinableSeries, val notes: String, val isLocal: Boolean)

/** Series [id]'s row of [type], or null where there is none, for both types alike. */
internal suspend fun localSeriesRow(
    type: StoredType,
    id: Long,
    mangaRepository: MangaRepository,
    novelRepository: NovelRepository,
): LocalSeriesRow? = when (type) {
    StoredType.NOVELS -> novelRepository.getById(id)?.let {
        LocalSeriesRow(CombinableSeries(id, it.title, it.url), it.notes.orEmpty(), LocalNovelSource.isLocal(it.source))
    }
    // Mihon's lookup throws on a missing row, which its own GetManga.await reads as none too.
    else -> runCatchingCancellable { mangaRepository.getMangaById(id) }.getOrNull()?.let {
        LocalSeriesRow(CombinableSeries(id, it.title, it.url), it.notes, it.source == LocalSource.ID)
    }
}

/**
 * A change to local volumes that went through or failed as [result]. [undo] puts the rows (and, for Organize files,
 * the files) and library entries back; [finish] tidies what only an Undo still needed, once the chance to undo has
 * passed. Both run on the app scope, so leaving the screen cuts neither off. [created] is the series a split made.
 */
class LocalVolumeMove internal constructor(
    val result: LocalMoveResult,
    private val undoing: suspend () -> LocalMoveResult,
    private val finishing: suspend () -> Unit,
    private val appScope: CoroutineScope,
    val created: Long? = null,
) {
    suspend fun undo(): LocalMoveResult = appScope.async { blockedAs({ it }) { undoing() } }.await()

    fun finish() {
        appScope.launch { finishing() }
    }
}

sealed interface LocalMoveResult {
    data object Moved : LocalMoveResult

    class RecoveryBlocked : IllegalStateException("Could not remove the database recovery copy")

    data class Failed(val error: Throwable) : LocalMoveResult
}

/**
 * Groups local series of one content type into volumes and takes them apart, without touching a file: combining
 * makes each other series' volumes the kept one's, splitting takes volumes out into a new series, and only rows
 * change (which series lists which volume, the chapters' owner, volume order and names), in one transaction, every
 * step undoable. Files move only by Organize files ([organizeFiles]), on the user's word.
 */
@Inject
@ContributesBinding(AppScope::class)
class CombineLocalVolumes(
    private val mangaRepository: MangaRepository,
    private val localManga: LocalSource,
    private val localNovels: LocalNovelSource,
    private val updateMangaFromRemote: UpdateMangaFromRemote,
    private val removeManga: RemoveMangaFromLibrary,
    private val novelRepository: NovelRepository,
    private val novelChapterRepository: NovelChapterRepository,
    private val chapterRepository: ChapterRepository,
    private val storageManager: StorageManager,
    private val novelSources: NovelSourceManager,
    private val libraryPreferences: LibraryPreferences,
    private val syncRules: NovelChapterSyncRules,
    private val tombstones: ChapterTombstoneRepository,
    private val coverCache: CoverCache,
    private val novelDownloadManager: () -> NovelDownloadManager,
    private val removeNovels: RemoveNovelsFromLibrary,
    private val chapterMoves: LocalChapterMoveRepository,
    private val networkToLocalManga: NetworkToLocalManga,
    private val mangaAdder: MangaLibraryAdder,
    private val novelAdder: NovelLibraryAdder,
    private val setEntryTitle: SetEntryTitle,
    private val localVolumes: LocalVolumeRepository,
    private val organizer: LocalOrganizer,
    private val seriesLocks: LocalSeriesLocks,
    private val context: Context,
    @AppCoroutineScope private val appScope: CoroutineScope,
    private val reconcileMergedChapters: ReconcileMergedChapters,
    private val carryCharacterSheet: CarryCharacterSheet,
    private val carryTranslation: CarryTranslation,
    private val recoveryPurge: RecoveryPurge,
) : LocalVolumeHandBack {

    /** The local series of [type] in the library, which a series can be added to as a volume. */
    suspend fun library(type: StoredType): List<CombinableSeries> = when (type) {
        StoredType.NOVELS -> novelRepository.getFavorites().filter { LocalNovelSource.isLocal(it.source) }
            .map { CombinableSeries(it.id, it.title, it.url) }
        else -> mangaRepository.getFavorites().filter { it.source == LocalSource.ID }
            .map { CombinableSeries(it.id, it.title, it.url) }
    }.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.title })

    suspend fun series(type: StoredType, ids: List<Long>): List<CombinableSeries> =
        ids.mapNotNull { row(type, it)?.series }

    private suspend fun row(type: StoredType, id: Long) = localSeriesRow(type, id, mangaRepository, novelRepository)

    /** Makes every volume [others] list volumes of [kept]; they leave the library. */
    suspend fun combine(type: StoredType, kept: CombinableSeries, others: List<CombinableSeries>): LocalVolumeMove =
        onApp {
            val folders = listOf(kept.folder) + others.map { it.folder }
            seriesLocks.withSeries(type, folders) {
                val before = localVolumes.all(type)
                val groups = LocalGroups(before)
                val remove = mutableListOf<VolumeOwner>()
                val add = mutableListOf<VolumeOwner>()
                val saved = localVolumes.loadedVolumes(type)
                val volumeRows = VolumeRows(saved, kept.folder)
                for (other in others) {
                    val held = before.filter { it.owner == other.folder }
                    remove += held
                    // A volume of the kept series' own folder that the other one held simply comes home, and a
                    // split-out series' own marker goes, since it names no folder for the kept one to list.
                    add += held.filter { it.folder != kept.folder && !groups.hasNoFolder(it.folder) }
                        .map { it.copy(owner = kept.folder) }
                    // Its own folder only when it lists it: a folder another series holds whole stays with that one.
                    if (!groups.hasNoFolder(other.folder) && !groups.isLentWhole(other.folder)) {
                        add += VolumeOwner(other.folder, VolumeOwner.WHOLE, kept.folder)
                    }
                    volumeRows.next(other.folder)
                    // A loose file Each its own showed as a volume is parked under `folder/file`, unread while its
                    // folder's loose files are one volume here, and comes home with them.
                    saved[other.folder].orEmpty().forEach { row ->
                        val (folder, volume) = localGroupUnit(other.folder, row.key)
                        volumeRows.move(row.key, localGroupKey(kept.folder, folder, volume))
                    }
                }
                // Read before the chapters move, while each series still lists only its own volumes. The others
                // first, so a volume of the kept folder one of them held takes its holder's notes; the kept series'
                // own only on its first combine, so a later Add volumes cannot refill a volume note emptied since.
                val firstCombine = before.none { it.owner == kept.folder }
                val notes = (others + listOfNotNull(kept.takeIf { firstCombine }))
                    .map { SeriesNotes(it.folder, seriesNotes(type, it.id), volumeKeysIn(type, it, kept)) }
                val move = regroup(
                    type = type,
                    folders = folders,
                    series = (listOf(kept) + others).associate { it.folder to it.id },
                    remove = remove,
                    add = add,
                    volumes = volumeRows.moves,
                    relist = listOf(kept.id),
                    leaving = others.map { it.id },
                )
                if (move.result !is LocalMoveResult.Moved) return@withSeries move
                carrySheets(type, others.map { it.id to kept.id })
                carryNotes(type, kept.folder, notes, move)
            }
        }

    /**
     * Gives each volume of a combined series that has no notes of its own the notes its series had, so a novel
     * combined in shows them under its own volume as it did under All. The series' own notes stay where they were.
     * Undo takes off only the copies still as written, and puts them back should it fail. A failed write costs only
     * the copies, never the combine's Undo.
     */
    private suspend fun carryNotes(
        type: StoredType,
        kept: String,
        notes: List<SeriesNotes>,
        move: LocalVolumeMove,
    ): LocalVolumeMove {
        // Each copy counts once it has landed, so one that fails partway leaves the Undo the ones before it.
        val written = mutableListOf<CopiedNote>()
        try {
            val held = notesOf(type, kept)
            notes.filter { it.text.isNotBlank() }
                .flatMap { series ->
                    series.keys.keys.filter { held[it].isNullOrBlank() }.map { CopiedNote(it, series) }
                }
                .distinctBy { it.key }
                .forEach {
                    localVolumes.setNotes(type, kept, it.key, it.series.text)
                    written += it
                }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            logcat(LogPriority.ERROR, e) { "Copying combined series' notes onto their volumes failed" }
        }
        if (written.isEmpty()) return move
        return LocalVolumeMove(
            result = move.result,
            undoing = {
                // An edit made since stays: only a copy still as written is taken off, or put back.
                val unchanged = notesOf(type, kept).let { now -> written.filter { now[it.key] == it.series.text } }
                unchanged.forEach { localVolumes.setNotes(type, kept, it.key, "") }
                move.undo().also { undone ->
                    if (undone is LocalMoveResult.Failed) {
                        val now = notesOf(type, kept)
                        unchanged.filter { now[it.key].isNullOrBlank() }
                            .forEach { localVolumes.setNotes(type, kept, it.key, it.series.text) }
                    } else {
                        carryEditsHome(type, kept, written - unchanged.toSet())
                    }
                }
            },
            finishing = move::finish,
            appScope = appScope,
            created = move.created,
        )
    }

    /**
     * An edited copy whose volume had no saved row before the combine stays under [kept] after the Undo moved the
     * volume back, since only saved rows move; it goes to the volume's own series, which it was written for, under
     * each key that series shows the volume's chapters by and that has no notes of its own. Where that series shows
     * them in no volume, or every such key has notes, the copy stays where it was written.
     */
    private suspend fun carryEditsHome(type: StoredType, kept: String, edited: List<CopiedNote>) {
        val left = notesOf(type, kept)
        edited.filter { it.series.folder != kept }.forEach { copy ->
            val text = left[copy.key]?.takeIf { it.isNotBlank() } ?: return@forEach
            val home = copy.series.folder
            val there = notesOf(type, home)
            val keys = copy.series.keys[copy.key].orEmpty().filter { there[it].isNullOrBlank() }
            if (keys.isEmpty()) return@forEach
            keys.forEach { localVolumes.setNotes(type, home, it, text) }
            localVolumes.setNotes(type, kept, copy.key, "")
        }
    }

    /**
     * A combined series' [folder], its own [text] notes, and the [keys] its volumes go by in the kept series, each
     * to the keys the series' own page shows the same chapters under.
     */
    private class SeriesNotes(val folder: String, val text: String, val keys: Map<String, Set<String>>)

    private class CopiedNote(val key: String, val series: SeriesNotes)

    private suspend fun notesOf(type: StoredType, series: String): Map<String, String?> =
        localVolumes.loadedVolumes(type)[series].orEmpty().associate { it.key to it.notes }

    private suspend fun seriesNotes(type: StoredType, id: Long): String = row(type, id)?.notes.orEmpty()

    /**
     * The keys [series]' volumes are shown under once it is part of [kept], each to the keys [series] showed them
     * under: both by their own Loose files setting, as the details page heads them, so a key goes when it says no
     * volume.
     */
    private suspend fun volumeKeysIn(
        type: StoredType,
        series: CombinableSeries,
        kept: CombinableSeries,
    ): Map<String, Set<String>> {
        val loose = if (type == StoredType.NOVELS) emptyMap() else localVolumes.loadedLooseFiles()
        val keys = LinkedHashMap<String, MutableSet<String>>()
        localChapterUrls(type, series.id, novelChapterRepository, chapterRepository).forEach { url ->
            val (folder, volume) = chapterVolumeUnit(type, url) ?: return@forEach
            val file = localChapterFile(url)
            val key = localShownVolumeKey(kept.folder, folder, volume, file, loose[kept.folder]) ?: return@forEach
            val home = localShownVolumeKey(series.folder, folder, volume, file, loose[series.folder])
            keys.getOrPut(key) { LinkedHashSet() }.addAll(listOfNotNull(home))
        }
        return keys
    }

    /**
     * Applies a backup's owner rows as a combine applies its own: a volume the backup puts in another series moves
     * there with its chapters' rows, kept state and saved rows, a series whose own folder the backup lends whole to
     * another leaves the library, and the owners list again. The backup wins over the device, as it does for merge
     * groups, and a restore offers no Undo. A row the device already holds changes nothing. Each series' rows come back
     * under their own lock, so one waiting for a repair, or failing, holds back only its own, and the throw names it.
     * Then each [restored] series the device groups otherwise follows the device ([settleRestored]).
     */
    suspend fun restoreOwners(type: StoredType, owners: List<VolumeOwner>, restored: List<String>) {
        val fresh = owners.distinct() - localVolumes.all(type).toSet()
        val steps = fresh.groupBy { it.owner }.values.map { rows ->
            rows.flatMap { listOf(it.folder, it.owner) }.distinct() to suspend { restoreGroup(type, rows) }
        } + restored.distinct().map { listOf(it) to suspend { settleRestored(type, it) } }
        val failures = steps.mapNotNull { (folders, restore) ->
            val result = try {
                restore()
            } catch (e: LocalSeriesBlockedException) {
                LocalMoveResult.Failed(e)
            }
            (result as? LocalMoveResult.Failed)?.let { "$folders: ${it.error.message}" }
        }
        check(failures.isEmpty()) { "Local volumes not restored: ${failures.joinToString("; ")}" }
    }

    /**
     * A restored series whose folder or volumes the device lends to another series, as a backup made before a
     * combine leaves it: the device's grouping wins, so a series lent whole leaves the library again and every
     * restored chapter of a lent volume folds onto the row of the series that lists it, read state merged.
     */
    private suspend fun settleRestored(type: StoredType, folder: String): LocalMoveResult? {
        val lentTo = localVolumes.all(type).filter { it.folder == folder && it.owner != folder }.map { it.owner }
        if (lentTo.isEmpty() || chapterMoves.localSeriesId(type, folder) == null) return null
        val folders = (listOf(folder) + lentTo).distinct()
        return seriesLocks.withSeries(type, folders) {
            val series = folders.mapNotNull { name ->
                chapterMoves.localSeriesId(type, name)?.let { name to it }
            }.toMap()
            val restoredId = series[folder] ?: return@withSeries null
            val groups = LocalGroups(localVolumes.all(type))
            val saved = localVolumes.loadedVolumes(type)
            // Its restored rows of a lent volume came from the backup, which wins where the two rows differ.
            val folds = foldRows(
                saved,
                saved[folder].orEmpty().mapNotNull { row ->
                    val (from, volume) = localGroupUnit(folder, row.key)
                    val to = groups.ownerOf(from, volume)
                    RowFollowing(folder, row, to).takeIf { to != folder && to in series }
                },
                backupAtTarget = false,
            )
            regroup(
                type = type,
                folders = folders,
                series = series,
                remove = emptyList(),
                add = emptyList(),
                volumes = folds.map { it.move },
                relist = (series - folder).values.toList(),
                leaving = listOf(restoredId).filter { groups.isLentWhole(folder) },
            ).also { it.finish() }.result.also {
                if (it !is LocalMoveResult.Moved) return@also
                writeFolded(type, folds)
                val wholeOwner = lentWhole(type, folder)?.let(series::get)
                if (groups.isLentWhole(folder) &&
                    wholeOwner != null
                ) {
                    carrySheets(type, listOf(restoredId to wholeOwner))
                }
            }
        }
    }

    /** The series that lists [folder] whole, if one does. */
    private suspend fun lentWhole(type: StoredType, folder: String): String? =
        localVolumes.all(type).firstOrNull { it.folder == folder && it.volume == VolumeOwner.WHOLE }?.owner

    /**
     * Adds the character sheet, glossary and translation settings of each series leaving the library to the one that
     * keeps its chapters, each pair (leaving, kept). The regroup has committed by then, so a failure costs only what
     * failed to carry and is logged.
     */
    private suspend fun carrySheets(type: StoredType, moves: List<Pair<Long, Long>>) = moves.forEach { (from, to) ->
        // Each on its own, so one failing leaves the other carried
        carryLogged("character sheet") { carryCharacterSheet.await(EntryId.of(type, from), EntryId.of(type, to)) }
        carryLogged("glossary") { carryTranslation.await(EntryId.of(type, from), EntryId.of(type, to)) }
    }

    private suspend fun carryLogged(what: String, carry: suspend () -> Unit) {
        try {
            carry()
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            logcat(LogPriority.ERROR, e) { "Carrying a combined series' $what failed" }
        }
    }

    /** A saved row of series [from] whose volume series [to] lists. */
    private data class RowFollowing(val from: String, val row: LocalVolume, val to: String)

    /** [move] takes a row to the series that lists its volume, where it is given [fields]' label and notes. */
    private class FoldedRow(val move: VolumeRowPair, val to: String, val fields: LocalVolume)

    /**
     * Each of [rows] moved to the key its new series reads it by, as a combine moves them, folded per field onto a
     * row already there: the backup's side wins, the target when [backupAtTarget]. The position is the target row's,
     * else the moved one's placed after the target's own, as a combine places it.
     */
    private fun foldRows(
        saved: Map<String, List<LocalVolume>>,
        rows: List<RowFollowing>,
        backupAtTarget: Boolean,
    ): List<FoldedRow> = rows.map { (from, row, to) ->
        val (folder, volume) = localGroupUnit(from, row.key)
        val key = localGroupKey(to, folder, volume)
        val there = saved.savedVolume(to, key)
        val end = saved[to]?.orderEnd()
        val position = there?.position ?: row.position?.let { p -> end?.plus(p) }
        val (won, lost) = if (backupAtTarget) there to row else row to there
        FoldedRow(
            VolumeRowPair(
                VolumeRowMove(from, row.key, to, key, position),
                VolumeRowMove(to, key, from, row.key, row.position),
            ),
            to,
            LocalVolume(key, null, won?.label ?: lost?.label, won?.notes ?: lost?.notes),
        )
    }

    // A moved row replaces the one at its key, so the fields that row won go back on after the regroup, over
    // whatever is there: the fold already chose them, which a restore's keep-the-device's rule would undo.
    private suspend fun writeFolded(type: StoredType, folds: List<FoldedRow>) = folds.forEach { fold ->
        fold.fields.label?.let { localVolumes.setLabel(type, fold.to, fold.fields.key, it) }
        fold.fields.notes?.let { localVolumes.setNotes(type, fold.to, fold.fields.key, it) }
    }

    private suspend fun restoreGroup(type: StoredType, fresh: List<VolumeOwner>): LocalMoveResult {
        val units = fresh.mapTo(HashSet()) { it.folder to it.volume }
        val before = localVolumes.all(type)
        val folders = (
            fresh.flatMap { listOf(it.folder, it.owner) } + before.map { it.owner }.filter { owner ->
                before.any { it.owner == owner && (it.folder to it.volume) in units }
            }
            ).distinct()
        return seriesLocks.withSeries(type, folders) {
            val now = localVolumes.all(type)
            val replaced = now.filter { (it.folder to it.volume) in units && it !in fresh }
            val series = folders.mapNotNull { folder ->
                chapterMoves.localSeriesId(type, folder)?.let { folder to it }
            }.toMap()
            val leaving = fresh.filter { it.volume == VolumeOwner.WHOLE && it.folder != it.owner }
                .mapNotNull { series[it.folder] }
            // A volume changing hands takes its saved order, name and notes, as a combine's do; the row the backup
            // restored at the new owner's key wins where both have one.
            val held = LocalGroups(now)
            val restored = LocalGroups(now - replaced.toSet() + fresh)
            val saved = localVolumes.loadedVolumes(type)
            val folds = foldRows(
                saved,
                series.keys.flatMap { from ->
                    saved[from].orEmpty().mapNotNull { row ->
                        val (folder, volume) = localGroupUnit(from, row.key)
                        val to = restored.ownerOf(folder, volume)
                        RowFollowing(from, row, to)
                            .takeIf { to != from && to in series && held.ownerOf(folder, volume) == from }
                    }
                },
                backupAtTarget = true,
            )
            regroup(
                type = type,
                folders = folders,
                series = series,
                remove = replaced,
                add = fresh,
                volumes = folds.map { it.move },
                relist = (fresh.map { it.owner } + replaced.map { it.owner }).distinct().mapNotNull { series[it] },
                leaving = leaving,
            ).also { it.finish() }.result.also {
                if (it !is LocalMoveResult.Moved) return@also
                writeFolded(type, folds)
                carrySheets(
                    type,
                    fresh.filter { it.volume == VolumeOwner.WHOLE && it.folder != it.owner }.mapNotNull { row ->
                        series[row.folder]?.let { from -> series[row.owner]?.let { to -> from to to } }
                    },
                )
            }
        }
    }

    /** Whether [series]' group waits on an organize or an import Replace that could neither finish nor be put back. */
    suspend fun waitsForRepair(type: StoredType, series: CombinableSeries): Boolean =
        seriesLocks.isBlocked(type, listOf(series.folder))

    /** Forgets what [series]' group waits on ([waitsForRepair]), leaving every file where it is, on the app scope. */
    suspend fun forgetUnfinished(type: StoredType, series: CombinableSeries) = appScope.async {
        organizer.forget(type, LocalGroups(localVolumes.all(type)).closure(listOf(series.folder)))
    }.await()

    /** Takes [series]' volumes [volumeKeys] out into one series of their own named [title], in the library. */
    suspend fun splitOut(
        type: StoredType,
        series: CombinableSeries,
        volumeKeys: List<String>,
        title: String,
    ): LocalVolumeMove {
        val folder = DiskUtil.buildValidFilename(title)
        return onApp {
            val folders = listOf(series.folder, folder)
            seriesLocks.withSeries(type, folders) {
                // A name a folder, another series or a group's rows hold would list as this series' own folder, or
                // meet those rows.
                val names =
                    storageManager.localRoot(type)?.listOrNull(context) ?: return@withSeries failed(missing(series))
                val held = names.mapNotNull { it.name } + localNamesHeld(type, chapterMoves, localVolumes)
                if (held.any { it.equals(folder, true) }) return@withSeries failed(taken(folder))
                val before = localVolumes.all(type)
                val units = volumeKeys.map { localGroupUnit(series.folder, it) }
                val created = when (type) {
                    StoredType.NOVELS -> novelRepository.insertOrGet(
                        Novel.create().copy(source = LocalNovelSource.ID, url = folder, title = folder),
                    )?.id ?: return@withSeries failed(missing(series))
                    else -> networkToLocalManga(
                        SManga.create().apply {
                            url = folder
                            this.title = folder
                        }.toDomainManga(LocalSource.ID),
                    ).id
                }
                // A loose file Each its own showed as a volume keeps its row under its own name, which goes with the
                // loose files, parked under the folder's key, to come home with them (local-novels.md, Loose files).
                val ownLoose = series.folder to VolumeOwner.LOOSE
                val eachLoose = if (ownLoose !in units) {
                    emptySet()
                } else {
                    localChapterUrls(type, series.id, novelChapterRepository, chapterRepository)
                        .filter { chapterVolumeUnit(type, it) == ownLoose }
                        .mapTo(HashSet()) {
                            localVolumeKey(series.folder, series.folder, VolumeOwner.LOOSE, localChapterFile(it), true)
                        }
                }
                val volumes = localVolumes.loadedVolumes(type)[series.folder].orEmpty()
                    .filter { it.key in volumeKeys || it.key in eachLoose }
                    .map { row ->
                        val (from, volume) = localGroupUnit(series.folder, row.key)
                        val key = localGroupKey(folder, from, volume)
                        VolumeRowPair(
                            VolumeRowMove(series.folder, row.key, folder, key, row.position),
                            VolumeRowMove(folder, key, series.folder, row.key, row.position),
                        )
                    }
                regroup(
                    type = type,
                    folders = folders,
                    series = mapOf(series.folder to series.id, folder to created),
                    remove = before.filter { (it.folder to it.volume) in units },
                    add = units.map { (from, volume) -> VolumeOwner(from, volume, folder) } +
                        VolumeOwner(folder, VolumeOwner.WHOLE, folder),
                    volumes = volumes,
                    relist = listOf(created, series.id),
                    joining = created,
                )
            }
        }
    }

    // A move the screen started finishes after the screen has closed, and nobody is then left to offer its
    // Undo, so its tidy runs at once.
    private suspend fun onApp(move: suspend () -> LocalVolumeMove): LocalVolumeMove {
        val running = appScope.async { blockedAs({ failed(it) }) { move() } }
        return try {
            running.await()
        } catch (e: CancellationException) {
            appScope.launch { running.await().finish() }
            throw e
        }
    }

    /**
     * Writes one regrouping and builds its undo. [leaving] entries leave the library, [joining] joins it, and the
     * [relist] entries list their chapters again. The caller holds the lock on [folders]; the undo runs later on the
     * app scope, so it takes it again. Both place the [series]' chapters as they find them then, so a chapter first
     * listed since goes back with its volume.
     */
    private suspend fun regroup(
        type: StoredType,
        folders: List<String>,
        series: Map<String, Long>,
        remove: List<VolumeOwner>,
        add: List<VolumeOwner>,
        volumes: List<VolumeRowPair>,
        relist: List<Long>,
        leaving: List<Long> = emptyList(),
        joining: Long? = null,
    ): LocalVolumeMove {
        val removal = removal(type)
        try {
            chapterMoves.regroup(type, series, remove, add, volumes.map { it.forward }) { chapterVolumeUnit(type, it) }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            return failed(LocalMoveResult.Failed(e))
        }
        // Who owns what in the folders the Undo gives volumes back to: it writes its rows only over this same state.
        // The rows have moved, so a failed read costs the Undo, which cannot then tell a change since, not the move.
        val handed = remove.mapTo(HashSet()) { it.folder }
        val left = runCatchingCancellable { localVolumes.all(type).filterTo(HashSet()) { it.folder in handed } }
            .onFailure { logcat(LogPriority.ERROR, it) { "Reading the volumes after a local volume move failed" } }
            .getOrNull()
        // The rows have moved, so a failure in the library steps after them must not lose the Undo.
        var tookOut = emptyMap<Long, Instant>()
        var hidden = emptySet<Long>()
        try {
            hidden = removal.hiddenWith(leaving)
            tookOut = removal.takeOut(leaving)
            joining?.let { addToLibrary(type, it) }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            logcat(LogPriority.ERROR, e) { "Updating the library after a local volume move failed" }
        }
        relist.forEach { relist(type, it) }
        // An organize since that kept every owner row (one that renamed nothing) shows only in these addresses:
        // the Undo hands chapters back by folder, so it would find none there and report a hand-back that moved none.
        // Unread, that check is skipped: at worst a hand-back reports done after moving none, which loses nothing.
        val regrouped = (remove + add).mapTo(HashSet()) { it.folder }
        val addresses = runCatchingCancellable { chaptersIn(type, series.values, regrouped) }
            .onFailure { logcat(LogPriority.WARN, it) { "Reading the chapters after a local volume move failed" } }
            .getOrNull()
        return LocalVolumeMove(
            result = LocalMoveResult.Moved,
            undoing = {
                seriesLocks.withSeries(type, folders) undo@{
                    // A later change to these volumes (a combine built on this one, an organize) makes this Undo's
                    // rows not the ones to put back, and writing them would take that change's chapters too. A move
                    // that added no row (a split-out series combined back home) shows that only in its folders.
                    val now = localVolumes.all(type)
                    if (!now.containsAll(add) || now.filterTo(HashSet()) { it.folder in handed } != left) {
                        return@undo LocalMoveResult.Failed(IllegalStateException("The volumes changed since"))
                    }
                    if (addresses != null && !chaptersIn(type, series.values, regrouped).containsAll(addresses)) {
                        return@undo LocalMoveResult.Failed(IllegalStateException("The files changed since"))
                    }
                    try {
                        chapterMoves.regroup(
                            type,
                            series,
                            remove = add,
                            add = remove,
                            volumes = volumes.map { it.back },
                        ) { chapterVolumeUnit(type, it) }
                    } catch (e: Exception) {
                        if (e is CancellationException) throw e
                        return@undo LocalMoveResult.Failed(e)
                    }
                    val _ = removal.restore(tookOut, hidden)
                    val _ = joining?.let { removal.await(listOf(it)) }
                    (relist + leaving).filter { it != joining }.forEach { relist(type, it) }
                    LocalMoveResult.Moved
                }
            },
            finishing = { removal.finish(tookOut.keys.toList()) },
            appScope = appScope,
            created = joining,
        )
    }

    /**
     * The chapter addresses in [folders], on a row or kept for a removed chapter, of series [ids] and of whichever
     * series lists those folders now, since a split since may have handed a volume to a series this move never named.
     */
    private suspend fun chaptersIn(type: StoredType, ids: Collection<Long>, folders: Set<String>): Set<String> {
        val listing = localVolumes.all(type).filter { it.folder in folders }.map { it.owner } + folders
        val owners = ids + listing.distinct().mapNotNull { chapterMoves.localSeriesId(type, it) }
        return owners.distinct().flatMap { id ->
            localChapterUrls(type, id, novelChapterRepository, chapterRepository) + tombstones.byOwner(type, id)
        }.filterTo(HashSet()) { chapterVolumeUnit(type, it)?.first in folders }
    }

    private fun removal(type: StoredType): EntryLibraryRemoval =
        if (type == StoredType.NOVELS) removeNovels else removeManga

    private suspend fun addToLibrary(type: StoredType, id: Long) {
        if (type == StoredType.NOVELS) {
            val novel = novelRepository.getById(id) ?: return
            val _ = novelAdder.addToBatch(NovelItem(novel.title, novel.url), LocalNovelSource.ID, emptyList())
        } else {
            val _ = mangaAdder.addToBatch(id, emptyList())
        }
    }

    /**
     * Lists series [id]'s chapters again from its files, answering whether it did. A failure leaves the list as it
     * was, since the change it follows has landed: a novel left with no book throws, where manga's refresh catches
     * its own. A folder with no chapter left fails the same way.
     */
    @IgnorableReturnValue
    private suspend fun relist(type: StoredType, id: Long): Boolean = try {
        relistOrThrow(type, id)
    } catch (e: Exception) {
        if (e is CancellationException) throw e
        logcat(LogPriority.WARN, e) { "Listing local series $id again failed" }
        false
    }

    // A local series merged with an online one is stitched again from the chapters this writes.
    private suspend fun relistOrThrow(type: StoredType, id: Long): Boolean =
        reconcileMergedChapters.afterPass { relistUnreconciled(type, id) }

    private suspend fun relistUnreconciled(type: StoredType, id: Long): Boolean = if (type == StoredType.NOVELS) {
        val novel = novelRepository.getById(id)
        val source = novel?.let { novelSources.get(it.source) }
        if (novel != null && source != null) {
            val _ = refreshNovelFromSource(
                novel,
                source,
                novelChapterRepository,
                novelRepository,
                libraryPreferences,
                syncRules,
                coverCache,
                novelDownloadManager = novelDownloadManager(),
                manualFetch = true,
            )
        }
        novel != null && source != null
    } else {
        updateMangaFromRemote(
            mangaRepository.getMangaById(id),
            fetchDetails = true,
            fetchChapters = true,
            manualFetch = true,
        ).isSuccess
    }

    /**
     * What Organize files gives [series] from its [title] and volume [labels] (group key to label), the series'
     * name made free of every folder, every other series of [type] (one in the database that is no longer in the
     * library still holds its address) and every folder a group's rows name. A folder another series lists volumes of keeps its name,
     * since that series' chapters are addressed by it.
     */
    suspend fun organizePlan(
        type: StoredType,
        series: CombinableSeries,
        title: String,
        labels: List<Pair<String, String>>,
    ) = withIOContext {
        localFileNames(type, series.folder, title, labels).let { names ->
            if (LocalGroups(
                    localVolumes.all(type),
                ).isLent(series.folder)
            ) {
                return@let names.copy(series = names.series.copy(to = series.folder))
            }
            val onDisk = storageManager.localRoot(type)?.listOrNull(context)?.mapNotNull { it.name }.orEmpty()
            // Its own name is its own to keep, in any letter case.
            val held = (onDisk + localNamesHeld(type, chapterMoves, localVolumes))
                .filterNotTo(HashSet()) { it.equals(series.folder, ignoreCase = true) }
            val free = freeName(names.series.to, held)
            names.copy(series = names.series.copy(to = free), taken = names.series.to.takeIf { it != free })
        }
    }

    /**
     * Whether Organize files can run on [series]: the provider must move and rename documents, which many do not,
     * and the action is hidden where it cannot.
     */
    suspend fun canOrganize(type: StoredType, series: CombinableSeries): Boolean = withIOContext {
        val parent = storageManager.localRoot(type) ?: return@withIOContext false
        val folders = LocalGroups(localVolumes.all(type)).foldersOf(series.folder)
        folders.isNotEmpty() && folders.all { parent.findFile(it)?.canMoveAndRename(context) == true }
    }

    /**
     * Series [id]'s folder on disk, or for a loose book the folder it sits in. Asked as `isFile`: a failed query
     * answers false to both questions, and reading that as "a loose book" would hand a caller the local folder
     * itself, where a volume's name can be another series'.
     */
    suspend fun folderOf(type: StoredType, id: Long): UniFile? = withIOContext {
        val series = series(type, listOf(id)).firstOrNull() ?: return@withIOContext null
        val parent = storageManager.localRoot(type) ?: return@withIOContext null
        parent.findFile(series.folder)?.let { if (it.isFile) parent else it }
    }

    fun hasRecoveryCopy(): Boolean = recoveryPurge.hasCopy()

    /**
     * Deletes series [id]'s volumes [keys], a manga volume folder with all it holds or a book, wherever the group
     * keeps it, for good, and lists the series again so their chapters leave it. Stops at the first that will not
     * delete. A manga folder's loose chapters are no one thing to delete, and stop it too. A series left with no
     * chapter loses its rows here and leaves the library, since a listing of no files is refused as a failed one.
     * Both must agree that nothing is left: the rows, since a failed listing looks empty too, and the listing,
     * which finds a file copied in since the last one.
     */
    suspend fun deleteVolumes(type: StoredType, id: Long, keys: List<String>): LocalMoveResult = onAppResult {
        val series = series(type, listOf(id)).firstOrNull()
            ?: return@onAppResult LocalMoveResult.Failed(IllegalStateException("No folder"))
        var emptied = false
        val result = seriesLocks.withSeries(type, series.folder) {
            val parent =
                storageManager.localRoot(type)
                    ?: return@withSeries LocalMoveResult.Failed(IllegalStateException("No folder"))
            // Only a volume this call deleted counts: one it could not find may be there all the same, since a
            // failed query reads as absent, and forgetting its kept state would then lose it for good.
            val gone = mutableListOf<String>()
            for (key in keys) {
                val (folder, volume) = localGroupUnit(series.folder, key)
                // Neither the loose chapters nor a name that leads out of the folder is a file of its own.
                if (!isChildName(folder) || !isChildName(volume)) break
                val target = containerOf(type, parent, folder, volume)?.findFile(volume) ?: break
                // A later volume can fail after an earlier one is already gone.
                if (gone.isEmpty() && !recoveryPurge.purge()) {
                    return@withSeries LocalMoveResult.Failed(LocalMoveResult.RecoveryBlocked())
                }
                // A book is a file, and its folder can be found under the same name; only a manga volume is a folder.
                val deleted = if (type == StoredType.NOVELS) target.deleteFile() else target.deleteTree()
                if (!deleted) break
                gone += key
            }
            val failed = keys.getOrNull(gone.size)
            val units = gone.associateWith { localGroupUnit(series.folder, it) }
            val deleted = units.mapValues { (_, unit) -> volumeChapterPrefix(type, unit.first, unit.second) }
            // A manga key may name a loose chapter that Each its own shows as a volume, addressed by itself.
            val chapters = if (type == StoredType.NOVELS) {
                emptyList()
            } else {
                units.values.map { (folder, volume) -> localChapterUrl(folder, VolumeOwner.LOOSE, volume) }
            }
            val emptiedRows = failed == null &&
                localChapterUrls(type, id, novelChapterRepository, chapterRepository).all {
                    it in chapters || chapterVolumeUnit(type, it) in units.values
                }
            val ownerRows = localVolumes.all(type).filter { (it.folder to it.volume) in units.values }
            // Their saved order and names would otherwise wait at those names for whatever is put there next.
            chapterMoves.forgetVolumes(type, id, series.folder, deleted, ownerRows, chapters)
            // The listing removes their rows and keeps their state, as for any file gone; the user chose to
            // delete these, so what is put at those names next starts unread.
            emptied = !relist(type, id) && emptiedRows
            if (emptied) chapterMoves.dropChapters(type, id)
            tombstones.forget(type, id, deleted.values.toList(), chapters)
            failed?.let { LocalMoveResult.Failed(IllegalStateException("Could not delete $it")) }
                ?: LocalMoveResult.Moved
        }
        // Outside the lock: the removal hands volumes back under each series' own.
        if (emptied) removal(type).await(listOf(id))
        result
    }

    /**
     * Takes [member], a folder of [series]' group renamed or removed outside the app, out of the group, in one
     * regrouping: its chapters' rows and kept states go to the member's own series, as a combine's Undo hands them
     * back, so their reading state is there once the folder is back and listed; with no series of its own they stay
     * and the next listing keeps their state as for any file gone. Refused while the folder is in the local folder.
     */
    suspend fun removeMember(type: StoredType, series: CombinableSeries, member: String): LocalMoveResult =
        onAppResult {
            seriesLocks.withSeries(type, series.folder) {
                val names = storageManager.localRoot(type)?.listOrNull(context)?.mapNotNull { it.name }
                    ?: return@withSeries missing(series)
                val rows = localVolumes.all(type).filter { it.folder == member && it.owner == series.folder }
                if (member in names || rows.isEmpty()) {
                    return@withSeries LocalMoveResult.Failed(IllegalStateException("$member is not a missing member"))
                }
                try {
                    handBackRows(type, series, rows)
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    return@withSeries LocalMoveResult.Failed(e)
                }
                relist(type, series.id)
                LocalMoveResult.Moved
            }
        }

    /**
     * Hands every volume each of [ids] lists from other folders back to the folders' own series, once it has left
     * the library for good; a split-out series' own marker goes with them. Those series list again, so the
     * folders show in Browse and their chapters carry their reading state.
     */
    override suspend fun handBack(type: StoredType, ids: List<Long>) {
        val local = ids.mapNotNull { row(type, it) }.filter { it.isLocal }.map { it.series }
        for (owner in local) {
            seriesLocks.withSeries(type, owner.folder) {
                val rows = localVolumes.all(type).filter { it.owner == owner.folder }
                if (rows.isEmpty()) return@withSeries
                handBackRows(type, owner, rows)
                rows.map { it.folder }.distinct().filter { it != owner.folder }
                    .mapNotNull { chapterMoves.localSeriesId(type, it) }.forEach { relist(type, it) }
            }
        }
    }

    /**
     * Takes [rows] of [owner] out of the group: the chapters' rows and kept states go to each folder's own series
     * where it has one, as a combine's Undo hands them back, and the volumes' saved order and names go with them,
     * keyed as their own folder keys them. Called under the series' lock.
     */
    private suspend fun handBackRows(type: StoredType, owner: CombinableSeries, rows: List<VolumeOwner>) {
        val members = rows.mapTo(HashSet()) { it.folder } - owner.folder
        val volumes = localVolumes.loadedVolumes(type)[owner.folder].orEmpty().mapNotNull { row ->
            val (folder, volume) = localGroupUnit(owner.folder, row.key)
            VolumeRowMove(owner.folder, row.key, folder, volume, row.position).takeIf { folder in members }
        }
        // The owner's chapters are the ones that move; each goes to the series its folder now lists under.
        chapterMoves.regroup(type, mapOf(owner.folder to owner.id), rows, emptyList(), volumes) {
            chapterVolumeUnit(type, it)
        }
    }

    private fun containerOf(type: StoredType, parent: UniFile, folder: String, volume: String): UniFile? =
        parent.volumeContainer(type, folder, volume)?.fold(parent as UniFile?) { dir, name ->
            dir?.findFile(name)?.takeUnless { it.isFile }
        }

    /** What every chapter address of volume [key] (a manga's folder, a novel's book) in [folder] starts with. */
    private fun volumeChapterPrefix(type: StoredType, folder: String, key: String): String = when (type) {
        StoredType.NOVELS -> LocalNovelSource.volumePathPrefix(folder, key)
        else -> localChapterUrl(folder, key, "")
    }

    private suspend fun onAppResult(work: suspend () -> LocalMoveResult) = appScope.async {
        blockedAs({ it }, work)
    }.await()

    /**
     * Moves [series]' files, wherever its group keeps them, into its own folder named as [names] gives them, with
     * every chapter's address and what is keyed by it, so read state stays. The rows go first and the files one
     * provider move or rename at a time after them, journaled; a step that fails puts back the steps before it.
     */
    suspend fun organizeFiles(
        type: StoredType,
        series: CombinableSeries,
        names: LocalFileNames,
        title: String? = null,
    ): LocalVolumeMove = onApp {
        val result = seriesLocks.withSeries(type, listOf(series.folder, names.series.to)) {
            // A folder that cannot be listed whole fails the plan before anything is written.
            val plan = try {
                organizePlanFor(type, series, names)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                return@withSeries null to LocalMoveResult.Failed(e)
            } ?: return@withSeries null to missing(series)
            plan to organizer.run(type, plan)
        }
        val (plan, outcome) = result
        if (plan == null || outcome !is LocalMoveResult.Moved) return@onApp failed(outcome)
        // A name chosen in place of the title becomes the title, so the two stay in step for both types.
        val entry = EntryId.of(type, series.id)
        val titleBefore = title?.let { setEntryTitle.await(entry, it) }
        relist(type, series.id)
        val undoing = suspend {
            seriesLocks.withSeries(type, plan.folders()) {
                // As for a regroup's Undo: a later change to the group's rows or address is not this one's to undo.
                // A series since given volumes of this folder addresses them by its name, which the Undo changes back.
                val now = localVolumes.all(type)
                val same = now.containsAll(plan.ownersAfter) &&
                    !LocalGroups(now).isLent(plan.toSeries) &&
                    series(type, listOf(series.id)).singleOrNull()?.folder == plan.toSeries
                if (same) {
                    organizer.run(type, plan.undoing())
                } else {
                    LocalMoveResult.Failed(IllegalStateException("The files changed since"))
                }
            }.also {
                if (it !is LocalMoveResult.Moved) return@also
                if (title != null) {
                    val _ = setEntryTitle.await(entry, titleBefore)
                }
                relist(type, series.id)
            }
        }
        LocalVolumeMove(outcome, undoing, {}, appScope)
    }

    /**
     * The plan that moves every volume [series] lists into its folder [names] names (made first when the series has
     * none, or is a loose book that now holds several), each named as [names] gives it: a manga volume folder or a
     * book is renamed in its own folder, then moved; a manga folder's loose chapters get a volume folder of their own
     * when the series holds more than them. Read from a fresh listing, so only what the series lists moves.
     */
    private suspend fun organizePlanFor(type: StoredType, series: CombinableSeries, names: LocalFileNames): Organize? {
        val root = storageManager.localRoot(type) ?: return null
        val own = series.folder
        val target = names.series.to
        val ownEntry = root.findFile(own)
        val rows = localVolumes.all(type)
        val groups = LocalGroups(rows)
        val listed = listedUrls(type, series)
        val units = listed.mapNotNull { chapterVolumeUnit(type, it) }.distinct()
        val parts = units.flatMap { (folder, volume) -> listOf(folder, volume) }.filter { it != VolumeOwner.LOOSE }
        if (!(parts + own + target).all(::isChildName)) return null
        val multi = units.size > 1
        val wanted = names.volumes.associate { it.from to it.to }
        val loneBook = type == StoredType.NOVELS && ownEntry?.isFile == true && !multi
        val needsFolder = !loneBook && (groups.hasNoFolder(own) || ownEntry?.isFile == true)
        if (ownEntry == null && !groups.hasNoFolder(own)) return null
        if (own != target && groups.isLent(own)) return null
        val base = if (needsFolder) listOf(target) else listOf(own)
        val steps = mutableListOf<FileStep>(FileStep.Rows())
        if (needsFolder) steps += FileStep.MakeFolder(base)
        // Names already in the folder the volumes land in, which a moved or renamed volume must not meet.
        val taken = if (needsFolder || loneBook) {
            mutableSetOf()
        } else {
            ownEntry?.listOrNull(context)?.mapNotNullTo(mutableSetOf()) { it.name } ?: return null
        }
        val rules = mutableListOf<UrlRule>()
        val keys = HashMap<String, String>()
        // The volumes this plan moves; any other the series lists keeps its owner row.
        val moved = HashSet<Pair<String, String>>()
        for ((folder, volume) in units) {
            val key = localGroupKey(own, folder, volume)
            if (loneBook) {
                if (own != target) steps += FileStep.Rename(listOf(own), target)
                rules += UrlRule(own, own, target, target)
                break
            }
            val asked = wanted[key] ?: continue
            if (type != StoredType.NOVELS && volume == VolumeOwner.LOOSE && folder == own && !multi) continue
            val inPlace = folder == own && !needsFolder && volume == asked
            val name = if (inPlace) asked else freeName(asked, taken)
            val container = root.volumeContainer(type, folder, volume) ?: return null
            if (type != StoredType.NOVELS && volume == VolumeOwner.LOOSE) {
                steps += FileStep.MakeFolder(base + name)
                // One by one, each with its own address rule: a chapter the listing hid stays, and so does its row.
                listed.filter { chapterVolumeUnit(type, it) == folder to volume }.map { it.substringAfter('/') }
                    .distinct().forEach { file ->
                        steps += FileStep.Move(container + file, base + name)
                        rules += UrlRule(folder, volume, target, name, file)
                    }
            } else {
                if (volume != name) steps += FileStep.Rename(container + volume, name)
                if (container != base) steps += FileStep.Move(container + name, base)
                rules += UrlRule(folder, volume, target, name)
            }
            if (key != name) keys[key] = name
            moved += folder to volume
        }
        if (!needsFolder && !loneBook && own != target) steps += FileStep.Rename(listOf(own), target)
        val before = rows.filter { it.owner == own }
        // A folder the series held whole, the loose chapters of one, and a volume this plan does not move (the
        // listing missed it) keep listing under it, so what is left there stays with its rows.
        val after = before.filter {
            it.folder != own &&
                (it.volume == VolumeOwner.WHOLE || it.volume == VolumeOwner.LOOSE || (it.folder to it.volume) !in moved)
        }
            .map { it.copy(owner = target) }
        return Organize(
            entryId = series.id,
            root = root.uri.toString(),
            fromSeries = own,
            toSeries = target,
            volumeKeys = keys,
            urls = rules,
            ownersBefore = before,
            ownersAfter = after,
            steps = steps,
        )
    }

    /** Every chapter address [series] lists now, read from its files under the lock the caller holds. */
    private suspend fun listedUrls(type: StoredType, series: CombinableSeries): List<String> = when (type) {
        StoredType.NOVELS -> localNovels.parseNovel(series.folder).chapters.orEmpty().map { it.path }
        else -> localManga.getMangaUpdate(
            SManga.create().apply {
                url = series.folder
                title = series.folder
            },
            emptyList(),
            fetchDetails = false,
            fetchChapters = true,
        ).chapters().map { it.url }
    }

    private fun failed(result: LocalMoveResult) = LocalVolumeMove(result, { result }, {}, appScope)

    private fun taken(folder: String) = LocalMoveResult.Failed(IllegalStateException("$folder is already taken"))

    private fun missing(series: CombinableSeries) =
        LocalMoveResult.Failed(IllegalStateException("${series.title}'s files are not in the local folder"))

    /**
     * The saved order and names of volumes joining [kept], read before they move. Each series that joins
     * is placed after the ones before it, kept order first; a series with no saved order of its own, or
     * joining one with none, keeps none, so its volumes sort among the rest as they come.
     */
    private class VolumeRows(
        private val saved: Map<String, List<LocalVolume>>,
        private val kept: String,
    ) {
        val moves = mutableListOf<VolumeRowPair>()
        private var from = kept
        private var base: Long? = 0L
        private var next: Long? = saved[kept]?.orderEnd()

        /** Starts on [series]' volumes, placed after those before it. */
        fun next(series: String) {
            from = series
            base = next
            val span = saved[series]?.orderEnd() ?: 0L
            next = next?.plus(span)
        }

        fun move(key: String, toKey: String) {
            val row = saved.savedVolume(from, key) ?: return
            val position = row.position?.let { p -> base?.plus(p) }
            moves += VolumeRowPair(
                VolumeRowMove(from, key, kept, toKey, position),
                VolumeRowMove(kept, toKey, from, key, row.position),
            )
        }
    }

    private class VolumeRowPair(val forward: VolumeRowMove, val back: VolumeRowMove)
}

/** A change to a series waiting for an organize's repair fails, as one over an unreadable folder does. */
private suspend fun <T> blockedAs(failed: (LocalMoveResult) -> T, work: suspend () -> T): T = try {
    work()
} catch (e: LocalSeriesBlockedException) {
    failed(LocalMoveResult.Failed(e))
}
