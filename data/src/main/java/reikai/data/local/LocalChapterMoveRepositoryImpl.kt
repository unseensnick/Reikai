package reikai.data.local

import app.cash.sqldelight.async.coroutines.awaitAsList
import app.cash.sqldelight.async.coroutines.awaitAsOneOrNull
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import logcat.LogPriority
import reikai.data.toDbValue
import reikai.domain.chapter.ChapterTombstoneRepository
import reikai.domain.library.StoredType
import reikai.domain.local.LocalChapterMoveRepository
import reikai.domain.local.LocalGroups
import reikai.domain.local.MovedChapter
import reikai.domain.local.MovedChapterFiles
import reikai.domain.local.SeriesRename
import reikai.domain.local.VolumeOwner
import reikai.domain.local.VolumeRowMove
import reikai.domain.translate.EntryTranslationSettingsRepository
import tachiyomi.core.common.util.system.logcat
import tachiyomi.data.Database
import tachiyomi.data.Local_move_pending

@Inject
@SingleIn(AppScope::class)
@ContributesBinding(AppScope::class)
class LocalChapterMoveRepositoryImpl(
    private val database: Database,
    private val tombstones: ChapterTombstoneRepository,
    private val movedFiles: MovedChapterFiles,
) : LocalChapterMoveRepository {

    private val queries = database.local_moveQueries
    private val ownerQueries = database.local_volume_ownerQueries

    override suspend fun forgetVolumes(
        type: StoredType,
        entryId: Long,
        series: String,
        volumes: Map<String, String>,
        owners: List<VolumeOwner>,
        chapters: List<String>,
    ) {
        val dbType = type.toDbValue()
        database.transaction {
            writeOwners(dbType, owners, emptyList())
            volumes.keys.forEach { key ->
                queries.forgetVolume(dbType, series, key)
                queries.forgetVolumePick(dbType, entryId, key)
            }
            tombstones.forget(type, entryId, volumes.values.toList(), chapters)
        }
    }

    override suspend fun dropChapters(type: StoredType, entryId: Long) {
        when (type) {
            StoredType.NOVELS -> queries.deleteNovelChapters(entryId)
            StoredType.MANGA -> queries.deleteMangaChapters(entryId)
        }
    }

    override suspend fun regroup(
        type: StoredType,
        series: Map<String, Long>,
        remove: List<VolumeOwner>,
        add: List<VolumeOwner>,
        volumes: List<VolumeRowMove>,
        unitOf: (String) -> Pair<String, String>?,
    ) {
        val dbType = type.toDbValue()
        carrying(type, series.entries.associate { (address, id) -> id to address }) { moved ->
            writeOwners(dbType, remove, add)
            // Each chapter goes where the table now says its volume lists, so a combine and its Undo move exactly
            // what changed hands, in any order, and a chapter the series held all along stays.
            val groups = LocalGroups(
                ownerQueries.getAll(dbType) { folder, volume, owner -> VolumeOwner(folder, volume, owner) }
                    .awaitAsList(),
            )
            // The owner may be a series this regroup did not name, when a change since has moved the folder's.
            val ids = HashMap(series)
            suspend fun idOf(address: String): Long? =
                ids[address] ?: database.localSeriesId(type, address)?.also { ids[address] = it }
            val moves = series.flatMap { (address, id) ->
                (chapterUrls(type, id) + tombstones.byOwner(type, id)).distinct().mapNotNull { url ->
                    val (folder, volume) = unitOf(url) ?: return@mapNotNull null
                    val owner = groups.ownerOf(folder, volume)
                    idOf(owner)?.takeIf { it != id }?.let { MovedChapter(id, address, url, it, owner, url) }
                }
            }
            moves.forEach { moveChapter(type, moved, it) }
            val arrived = moves.groupBy({ it.toOwner }, { it.toUrl })
            volumes.forEach {
                queries.forgetVolume(dbType, it.toSeries, it.toKey)
                queries.moveVolume(it.toSeries, it.toKey, it.position, dbType, it.fromSeries, it.fromKey)
            }
            arrived.forEach { (owner, urls) -> tombstones.settle(type, owner, urls) }
        }
    }

    override suspend fun organize(
        type: StoredType,
        rename: SeriesRename,
        remove: List<VolumeOwner>,
        add: List<VolumeOwner>,
        inTransaction: suspend () -> Unit,
        movedUrl: (String) -> String,
    ) {
        carrying(type, mapOf(rename.id to rename.fromSeries)) { moved ->
            writeOwners(type.toDbValue(), remove, add)
            renameRows(type, rename, moved, movedUrl)
            inTransaction()
        }
    }

    // The rows move in one transaction, recording what lives outside the database as still to carry, which follows
    // once it commits; a move that rolls back carries nothing. Where each of the [sources]' chapters was keyed is read
    // first, outside the transaction, as lookups read it (the folder's copy included).
    private suspend fun carrying(type: StoredType, sources: Map<Long, String>, block: suspend (Moving) -> Unit) {
        val moved = Moving(sources.mapValues { (id, address) -> movedFiles.keyedEpochs(type, id, address) })
        database.transaction {
            block(moved)
            moved.chapters.forEach { (fromOwner, fromSeries, fromUrl, toOwner, toSeries, toUrl) ->
                queries.addPendingCarry(type.toDbValue(), fromOwner, fromSeries, fromUrl, toOwner, toSeries, toUrl)
            }
        }
        if (moved.chapters.isEmpty()) return
        // The rows have moved, so a failure here must not read as a move that did not happen, which the caller would
        // put back; what is still to carry is recorded, and the next start takes it up.
        try {
            replayCarries()
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            logcat(LogPriority.ERROR) { "Carrying files after a local move failed: ${e.javaClass.simpleName}" }
        }
    }

    // What a move carried, and where each source series' chapters were keyed, null where that could not be read
    private class Moving(val keyedBy: Map<Long, ((String) -> String)?>) {
        val chapters = mutableListOf<MovedChapter>()
    }

    // One replay at a time, so a start's and a move's never carry the same chapter twice at once
    private val replaying = Mutex()

    override suspend fun replayCarries() = replaying.withLock {
        val pending = queries.pendingCarries().awaitAsList()
        // Every hidden mark first, since a mark waits for no folder; where one could not follow, neither the rest of its
        // move nor a later one from the same places goes on, as each row is the only record of it
        val untold = HashSet<Pair<Long, String>>()
        runsOf(pending.filter { it.to_tell != 0L }).forEach { rows ->
            val places = placesOf(rows)
            if (places.any(untold::contains) || !told(rows)) untold += places
        }
        // The series addresses a run that failed leaves or lands in, whose later ones wait for it, as they may go on
        // from where it lands
        val waiting = untold
        for (rows in runsOf(pending)) {
            val places = placesOf(rows)
            if (places.any(waiting::contains)) {
                waiting += places
                continue
            }
            val carried = try {
                movedFiles.carry(typeOf(rows), rows.map { it.toMoved() })
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                // Never the move's own result: its rows have moved, and an Undo must still be built from them
                logcat(LogPriority.ERROR, e) { "A local move's stored translations could not be carried" }
                false
            }
            if (carried) queries.forgetPendingCarries(rows.map { it._id }) else waiting += places
        }
    }

    private suspend fun told(rows: List<Local_move_pending>): Boolean = try {
        movedFiles.landed(typeOf(rows), rows.map { it.toMoved() })
        queries.toldPendingCarries(rows.map { it._id })
        true
    } catch (e: Exception) {
        if (e is CancellationException) throw e
        logcat(LogPriority.ERROR) { "A local move's hidden marks could not follow: ${e.javaClass.simpleName}" }
        false
    }

    private fun typeOf(rows: List<Local_move_pending>) =
        StoredType.entries.first { it.toDbValue() == rows.first().content_type }

    private fun placesOf(rows: List<Local_move_pending>) =
        rows.first().let { listOf(it.content_type to it.from_series, it.content_type to it.to_series) }

    // In the order written, a run of one pair of folders at a time, since a later move may start where an earlier one
    // ends; a row goes only once its carry held. No run lands where it starts, so one carried twice, a kill having
    // cut off its rows' delete, finds nothing left to move
    private fun runsOf(pending: List<Local_move_pending>): List<List<Local_move_pending>> {
        val runs = mutableListOf<MutableList<Local_move_pending>>()
        val starts = HashSet<String>()
        val landings = HashSet<String>()
        pending.forEach { row ->
            val meets = row.from_url in starts || row.from_url in landings || row.to_url in starts
            if (meets || runs.lastOrNull()?.last()?.samePlaces(row) != true) {
                runs += mutableListOf<Local_move_pending>()
                starts.clear()
                landings.clear()
            }
            runs.last() += row
            starts += row.from_url
            landings += row.to_url
        }
        return runs
    }

    private fun Local_move_pending.samePlaces(other: Local_move_pending) =
        content_type == other.content_type && from_owner == other.from_owner && from_series == other.from_series &&
            to_owner == other.to_owner && to_series == other.to_series

    private suspend fun writeOwners(dbType: Long, remove: List<VolumeOwner>, add: List<VolumeOwner>) {
        remove.forEach { ownerQueries.forget(dbType, it.folder, it.volume) }
        add.forEach { ownerQueries.setOwner(dbType, it.folder, it.volume, it.owner) }
    }

    override suspend fun rename(
        type: StoredType,
        rename: SeriesRename,
        movedUrl: (String) -> String,
    ) {
        carrying(type, mapOf(rename.id to rename.fromSeries)) { moved -> renameRows(type, rename, moved, movedUrl) }
    }

    override suspend fun relinkMember(
        type: StoredType,
        rename: SeriesRename,
        member: String,
        to: String,
        movedUrl: (String) -> String,
    ) {
        carrying(type, mapOf(rename.id to rename.fromSeries)) { moved ->
            ownerQueries.renameFolder(to, member, type.toDbValue())
            renameRows(type, rename, moved, movedUrl)
        }
    }

    override suspend fun localAddresses(type: StoredType): Set<String> = when (type) {
        StoredType.NOVELS -> queries.localNovelUrls()
        StoredType.MANGA -> queries.localMangaUrls()
    }.awaitAsList().toSet()

    override suspend fun localSeriesId(type: StoredType, address: String): Long? = database.localSeriesId(
        type,
        address,
    )

    private suspend fun renameRows(
        type: StoredType,
        rename: SeriesRename,
        moved: Moving,
        movedUrl: (String) -> String,
    ) {
        val dbType = type.toDbValue()
        setAddress(type, rename.id, rename.toSeries)
        ownerQueries.renameOwner(rename.toSeries, dbType, rename.fromSeries)
        // A kept state's address follows the rename as a row's does, so a chapter that comes back finds it.
        val rows = chapterUrls(type, rename.id).toSet()
        val urls = rows + tombstones.byOwner(type, rename.id)
        // A chapter whose own address stays still moves when its series' does, since its translation is kept by both
        val moves = urls
            .map { MovedChapter(rename.id, rename.fromSeries, it, rename.id, rename.toSeries, movedUrl(it)) }
            .filter { it.fromUrl != it.toUrl || it.fromSeries != it.toSeries }
        // Two listed chapters must not meet at one address, even if the storage provider sees no collision. One landing
        // on a removed chapter's address takes its kept state in the settle below, as a file coming back there does.
        val targets = hashSetOf<String>()
        val listed = moves.filter { it.fromUrl in rows }
        check(listed.all { targets.add(it.toUrl) && (it.fromUrl == it.toUrl || it.toUrl !in rows) }) {
            "Another chapter is already at the destination"
        }
        moves.forEach { moveChapter(type, moved, it) }
        rename.volumes.forEach { (from, to) ->
            if (to != from) queries.forgetVolume(dbType, rename.fromSeries, to)
            queries.renameVolume(to, dbType, rename.fromSeries, from)
            queries.renameVolumePick(to, dbType, rename.id, from)
        }
        if (rename.toSeries != rename.fromSeries) queries.forgetSeriesVolumes(dbType, rename.toSeries)
        queries.renameVolumeSeries(rename.toSeries, dbType, rename.fromSeries)
        if (type == StoredType.MANGA && rename.toSeries != rename.fromSeries) {
            // The default is no row, so one a gone series left at the new name is cleared rather than inherited.
            database.local_manga_looseQueries.clear(rename.toSeries)
            database.local_manga_looseQueries.renameSeries(rename.toSeries, rename.fromSeries)
        }
        tombstones.settle(type, rename.id, moves.filter { it.fromUrl != it.toUrl }.map { it.toUrl })
    }

    private suspend fun chapterUrls(type: StoredType, id: Long): List<String> = when (type) {
        StoredType.NOVELS -> queries.novelChapterUrls(id)
        StoredType.MANGA -> queries.mangaChapterUrls(id)
    }.awaitAsList()

    private suspend fun setAddress(type: StoredType, id: Long, url: String) {
        when (type) {
            StoredType.NOVELS -> queries.renameNovel(url, id)
            StoredType.MANGA -> queries.renameManga(url, id)
        }
    }

    // The one step every verb moves a chapter by, so what lives outside the database ([moved]) can never be left out.
    // A tombstone at the address, a chapter with no row, moves with the rows' corrections; one landing
    // where a row already is folds onto that row in the settle that ends the transaction.
    private suspend fun moveChapter(type: StoredType, moved: Moving, move: MovedChapter) {
        moved.chapters += move
        val (fromOwner, _, fromUrl, toOwner, _, toUrl) = move
        // Read before the rows move: the epoch the chapter's old answers were keyed under where it is now
        val keyedEpoch = moved.keyedBy[fromOwner]?.invoke(fromUrl) ?: keyedEpochOf(type, fromOwner, fromUrl)
        if (fromOwner == toOwner && fromUrl == toUrl) {
            keepKeyedAs(type, move, keyedEpoch)
            return
        }
        val arriving = database.localChapterId(type, fromOwner, fromUrl)
        if (arriving != null && database.localChapterId(type, toOwner, toUrl) != null) {
            // Both series hold a row here, so the arriving one becomes a kept state that the settle folds on.
            tombstones.capturing(type, fromOwner, listOf(arriving), emptyList()) { deleteChapter(type, arriving) }
        } else if (arriving != null) {
            // A missing destination owns its decisions even at lower revisions. Keeping the
            // arriving key would let a later backup compare revisions of unrelated releases.
            when (type) {
                StoredType.NOVELS -> {
                    queries.yieldNovelKey(arriving, toOwner, toUrl)
                    queries.yieldNovelDecisions(arriving, toOwner, toUrl)
                    queries.adoptNovelMoveKey(arriving, toOwner, toUrl)
                }
                StoredType.MANGA -> {
                    queries.yieldMangaKey(arriving, toOwner, toUrl)
                    queries.yieldMangaDecisions(arriving, toOwner, toUrl)
                    queries.adoptMangaMoveKey(arriving, toOwner, toUrl)
                }
            }
        }
        when (type) {
            StoredType.NOVELS -> {
                queries.moveNovelChapter(toOwner, toUrl, fromOwner, fromUrl)
                queries.moveNovelNumberOverride(toOwner, toUrl, fromOwner, fromUrl)
                queries.moveNovelCopyMark(toOwner, toUrl, fromOwner, fromUrl)
            }
            StoredType.MANGA -> {
                queries.moveMangaChapter(toOwner, toUrl, fromOwner, fromUrl)
                queries.moveMangaHistory(toOwner, toUrl)
                queries.moveMangaNumberOverride(toOwner, toUrl, fromOwner, fromUrl)
                queries.moveMangaCopyMark(toOwner, toUrl, fromOwner, fromUrl)
            }
        }
        queries.moveTranslationChapter(toOwner, toUrl, type.toDbValue(), fromOwner, fromUrl)
        queries.moveTranslationFix(toOwner, toUrl, type.toDbValue(), fromOwner, fromUrl)
        queries.moveTranslationRenewal(toOwner, toUrl, type.toDbValue(), fromOwner, fromUrl).await()
        keepKeyedAs(type, move, keyedEpoch)
        val landed = database.localChapterId(type, toOwner, toUrl)
        if (arriving != null && landed != null) {
            queries.moveSegmentTags(toOwner, landed, type.toDbValue(), fromOwner, arriving)
        }
        // What the moves above left behind is what the new owner already keyed at the address.
        when (type) {
            StoredType.NOVELS -> queries.forgetNovelExtras(fromOwner, fromUrl)
            StoredType.MANGA -> queries.forgetMangaExtras(fromOwner, fromUrl)
        }.await()
        queries.forgetTranslationExtras(type.toDbValue(), fromOwner, fromUrl).await()
        tombstones.move(type, fromOwner, fromUrl, toOwner, toUrl)
    }

    // The chapter's answers stay keyed by the series address it first left, which a move into another series records
    private suspend fun keepKeyedAs(type: StoredType, move: MovedChapter, keyedEpoch: String?) {
        if (move.fromSeries == move.toSeries) return
        database.translationQueries.fillKeyedAs(type.toDbValue(), move.toOwner, move.toUrl, move.fromSeries, keyedEpoch)
    }

    // The database's alone, where the folder's could not be read: one it already carries from an earlier move first, else
    // its series' epoch and its own composed, [RETIRED] where its lookup ended
    private suspend fun keyedEpochOf(type: StoredType, owner: Long, url: String): String? {
        val translation = database.translationQueries
        val row = translation.chapterEpochsOf(type.toDbValue(), listOf(owner)).awaitAsList()
            .firstOrNull { it.chapter_url == url }
        row?.keyed_epoch?.let { return it }
        val seriesEpoch = translation.seriesEpoch(type.toDbValue(), owner).awaitAsOneOrNull()?.epoch
        return EntryTranslationSettingsRepository.legacyEpochOf(seriesEpoch, row?.epoch)
            ?: EntryTranslationSettingsRepository.RETIRED
    }

    private suspend fun deleteChapter(type: StoredType, id: Long) {
        when (type) {
            StoredType.NOVELS -> queries.deleteNovelChapter(id)
            StoredType.MANGA -> queries.deleteMangaChapter(id)
        }
    }
}

/** The id of the local series of [type] at [address]; every reader of a local series by its address asks this. */
internal suspend fun Database.localSeriesId(type: StoredType, address: String): Long? = when (type) {
    StoredType.NOVELS -> local_moveQueries.localNovelId(address)
    StoredType.MANGA -> local_moveQueries.localMangaId(address)
}.awaitAsOneOrNull()

/** The id of the chapter at [url] of local series row [owner], or null where none is. */
internal suspend fun Database.localChapterId(type: StoredType, owner: Long, url: String): Long? = when (type) {
    StoredType.NOVELS -> local_moveQueries.novelChapterIdAt(owner, url)
    StoredType.MANGA -> local_moveQueries.mangaChapterIdAt(owner, url)
}.awaitAsOneOrNull()
