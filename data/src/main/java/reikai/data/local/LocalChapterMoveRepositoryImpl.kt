package reikai.data.local

import app.cash.sqldelight.async.coroutines.awaitAsList
import app.cash.sqldelight.async.coroutines.awaitAsOneOrNull
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import reikai.data.toDbValue
import reikai.domain.chapter.ChapterTombstoneRepository
import reikai.domain.library.StoredType
import reikai.domain.local.ChapterMove
import reikai.domain.local.LocalChapterMoveRepository
import reikai.domain.local.LocalGroups
import reikai.domain.local.SeriesRename
import reikai.domain.local.VolumeOwner
import reikai.domain.local.VolumeRowMove
import tachiyomi.data.Database

@Inject
@SingleIn(AppScope::class)
@ContributesBinding(AppScope::class)
class LocalChapterMoveRepositoryImpl(
    private val database: Database,
    private val tombstones: ChapterTombstoneRepository,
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
        database.transaction {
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
            val moves = series.values.flatMap { id ->
                (chapterUrls(type, id) + tombstones.byOwner(type, id)).distinct().mapNotNull { url ->
                    val (folder, volume) = unitOf(url) ?: return@mapNotNull null
                    idOf(groups.ownerOf(folder, volume))?.takeIf { it != id }?.let { Triple(id, it, url) }
                }
            }
            moves.forEach { (from, to, url) -> moveChapter(type, from, to, ChapterMove(url, url)) }
            val arrived = moves.groupBy({ it.second }, { it.third })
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
        database.transaction {
            writeOwners(type.toDbValue(), remove, add)
            renameRows(type, rename, movedUrl)
            inTransaction()
        }
    }

    private suspend fun writeOwners(dbType: Long, remove: List<VolumeOwner>, add: List<VolumeOwner>) {
        remove.forEach { ownerQueries.forget(dbType, it.folder, it.volume) }
        add.forEach { ownerQueries.setOwner(dbType, it.folder, it.volume, it.owner) }
    }

    override suspend fun rename(
        type: StoredType,
        rename: SeriesRename,
        movedUrl: (String) -> String,
    ) {
        database.transaction {
            renameRows(type, rename, movedUrl)
        }
    }

    override suspend fun relinkMember(
        type: StoredType,
        rename: SeriesRename,
        member: String,
        to: String,
        movedUrl: (String) -> String,
    ) {
        database.transaction {
            ownerQueries.renameFolder(to, member, type.toDbValue())
            renameRows(type, rename, movedUrl)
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

    private suspend fun renameRows(type: StoredType, rename: SeriesRename, movedUrl: (String) -> String) {
        val dbType = type.toDbValue()
        setAddress(type, rename.id, rename.toSeries)
        ownerQueries.renameOwner(rename.toSeries, dbType, rename.fromSeries)
        // A kept state's address follows the rename as a row's does, so a chapter that comes back finds it.
        val urls = chapterUrls(type, rename.id) + tombstones.byOwner(type, rename.id)
        val moves = urls.distinct().map { ChapterMove(it, movedUrl(it)) }.filter { it.fromUrl != it.toUrl }
        moves.forEach { moveChapter(type, rename.id, rename.id, it) }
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
        tombstones.settle(type, rename.id, moves.map { it.toUrl })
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

    // A tombstone at the address, a chapter with no row, moves with the rows' corrections; one landing
    // where a row already is folds onto that row in the settle that ends the transaction.
    private suspend fun moveChapter(type: StoredType, fromOwner: Long, toOwner: Long, move: ChapterMove) {
        val (fromUrl, toUrl) = move
        if (fromOwner == toOwner && fromUrl == toUrl) return
        val arriving = chapterIdAt(type, fromOwner, fromUrl)
        if (arriving != null && chapterIdAt(type, toOwner, toUrl) != null) {
            // Both series hold a row here, so the arriving one becomes a kept state that the settle folds on.
            tombstones.capturing(type, fromOwner, listOf(arriving), emptyList()) { deleteChapter(type, arriving) }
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
        // What the moves above left behind is what the new owner already keyed at the address.
        when (type) {
            StoredType.NOVELS -> queries.forgetNovelExtras(fromOwner, fromUrl)
            StoredType.MANGA -> queries.forgetMangaExtras(fromOwner, fromUrl)
        }.await()
        tombstones.move(type, fromOwner, fromUrl, toOwner, toUrl)
    }

    private suspend fun chapterIdAt(type: StoredType, owner: Long, url: String): Long? = when (type) {
        StoredType.NOVELS -> queries.novelChapterIdAt(owner, url)
        StoredType.MANGA -> queries.mangaChapterIdAt(owner, url)
    }.awaitAsOneOrNull()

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
