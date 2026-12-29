package reikai.data.chapter

import app.cash.sqldelight.async.coroutines.awaitAsList
import app.cash.sqldelight.async.coroutines.awaitAsOne
import app.cash.sqldelight.async.coroutines.awaitAsOneOrNull
import app.cash.sqldelight.coroutines.asFlow
import dev.zacsweers.metro.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import reikai.data.chapterNameFold
import reikai.data.readInChunks
import reikai.domain.chapter.compatibleReleaseNames
import reikai.domain.library.StoredType
import tachiyomi.data.Chapter_relink
import tachiyomi.data.Database

data class ReleaseRow(
    val id: Long,
    val owner: Long,
    val source: String,
    val titleUrl: String,
    val title: String,
    val url: String,
    val name: String,
    val number: Double,
    val groups: List<String>,
    val since: Long?,
    val read: Boolean,
    val bookmark: Boolean,
    val progress: Long,
    val key: String?,
    val recovery: Long?,
    val confirmed: Long?,
    val correction: Double?,
    val marked: String?,
    val group: Long?,
    val visits: Long,
    val sessions: Long,
    val decisions: Long,
    val translated: Long,
    val extra: Long,
    val moves: Long,
    val pending: Long,
    val savedSourceNumber: Double? = null,
    val volume: String? = null,
    val exactNumber: String? = null,
    val language: String? = null,
    val disputedName: String? = null,
    val disputedNumber: Double? = null,
    val originalNumber: Double? = null,
) {
    private val retainedCorrection get() = since != null && savedSourceNumber != null
    val edited get() = correction != null || marked != null || retainedCorrection

    // A displaced target shares its URL with the active release, including URL-based edits and translations.
    internal val hasOwnState get() = read || bookmark || progress != 0L || visits != 0L || sessions != 0L ||
        extra != 0L || decisions != 0L || moves != 0L || pending != 0L || retainedCorrection
    val protected get() = hasOwnState || edited || translated != 0L
}

data class FileBinding(val root: String, val from: String, val to: String, val proof: String)

/** Progress and history belong to the surviving release. Undo must never write older values over them. */
@Serializable
data class ReleaseBinding(
    val id: Long,
    val source: String,
    val titleUrl: String,
    val name: String,
    val since: Long?,
    val confirmed: Boolean,
    val aliasExisted: Boolean,
    val displaced: Long?,
    val hidden: Boolean,
    val number: Double? = null,
    val raw: Double? = null,
) {
    fun encode() = Json.encodeToString(serializer(), this).encodeToByteArray()

    fun matches(row: ReleaseRow) = row.id == id && row.source == source && row.titleUrl == titleUrl &&
        row.name == name && row.since == since && (number == null || number == row.number)
}

fun Chapter_relink.binding(previous: Boolean): ReleaseBinding {
    check(state_version == 1L)
    val bytes = if (previous) old_state else expected_state
    return Json.decodeFromString(ReleaseBinding.serializer(), bytes.decodeToString())
}

data class RecentLink(
    val type: StoredType,
    val owner: Long,
    val id: Long,
    val title: String,
    val name: String,
    val pending: Boolean,
    val sequence: Long,
    val batch: String,
)

private fun releaseType(manga: String?) = if (manga == null) StoredType.NOVELS else StoredType.MANGA

@Inject
class ReleaseLedger(private val db: Database) {
    val queries = db.release_lifecycleQueries
    private val references = db.release_referenceQueries

    suspend fun <T> atomic(block: suspend () -> T): T = db.transactionWithResult { block() }

    fun observeMoves() = queries.moves { manga, owner, id, title, name, pending, seq, batch ->
        RecentLink(releaseType(manga), owner, id, title.orEmpty(), name.orEmpty(), pending != null, seq, batch)
    }.asFlow().map { it.awaitAsList() }.flowOn(Dispatchers.IO)

    /** Only an actual local move can vouch for a former link. Portable aliases reserve it. */
    suspend fun formerLinks(type: StoredType, owner: Long, rows: List<ReleaseRow>): Map<Long, String> {
        val current = rows.associateBy { it.recovery }
        return buildMap {
            for (move in queries.permittedMoves(owner, type == StoredType.MANGA).awaitAsList()) {
                val row = current[move.recovery_id] ?: continue
                if (row.moves != move.sequence || row.url != move.new_address ||
                    (row.since != null && row.confirmed == null)
                ) {
                    continue
                }
                val expected = move.binding(false)
                if (expected.copy(since = row.since).matches(row) && expected.displaced == null) {
                    put(row.id, move.old_address)
                }
            }
        }
    }

    /** Older backups know only a URL. A contiguous chain of permitted local repairs
     * can vouch for it, never an imported alias or a link the reader undid. */
    suspend fun repairHistory(type: StoredType, owner: Long, rows: List<ReleaseRow>): Map<Long, Set<String>> {
        val moves = queries.permittedMoves(owner, type == StoredType.MANGA).awaitAsList().groupBy { it.recovery_id }
        return buildMap {
            for (row in rows) {
                if (row.since != null || row.pending != 0L) continue
                val path = moves[row.recovery] ?: continue
                val links = path.sortedByDescending { it.sequence }.mapNotNull { move ->
                    val expected = move.binding(false)
                    if (expected.displaced != null || !expected.matches(row)) return@mapNotNull null
                    VerifiedLink(move.sequence, move.old_address, move.new_address)
                }
                put(row.id, links.verifiedPredecessors(row.url, row.moves))
            }
        }
    }

    suspend fun displaced(type: StoredType, owner: Long) =
        queries.historyForOwner(owner, type == StoredType.MANGA).awaitAsList().mapNotNullTo(hashSetOf()) {
            it.binding(true).displaced
        }

    /** A displaced empty target is local undo state, never another release to match or export. */
    suspend fun placeholders(type: StoredType, owners: Collection<Long>): Set<Long> = readInChunks(owners) { ids ->
        val links = db.download_releaseQueries.downloadRelinks(ids, type == StoredType.MANGA).awaitAsList()
        val expected = links.mapNotNull { link ->
            link.binding(true).displaced?.let { id -> link.owner_id to (id to link.new_address) }
        }.groupBy({ it.first }, { it.second })
        if (expected.isEmpty()) return@readInChunks emptyList()
        val addresses = expected.mapValues { it.value.toMap() }
        val aliases = aliases(type, expected.keys)
        val claimed = queries.claimedRecoveries(expected.keys, type == StoredType.MANGA).awaitAsList().toSet()
        rows(type, expected.keys).mapNotNull { row ->
            row.id.takeIf {
                row.since != null && row.url == addresses[row.owner]?.get(row.id) && row.confirmed == null &&
                    !row.hasOwnState && row.id !in aliases && row.recovery != null && row.recovery !in claimed
            }
        }
    }.toSet()

    suspend fun expired(cutoff: Long) = queries.expired(cutoff) { manga, _, owner, id ->
        (releaseType(manga) to owner) to id
    }.awaitAsList().groupBy({ it.first }, { it.second })

    suspend fun pending() = queries.pendingOwners { manga, owner, id ->
        Triple(releaseType(manga), owner, id)
    }.awaitAsList()

    suspend fun forget(id: Long, sequence: Long) {
        check(queries.forget(id, sequence) == 1L)
    }

    suspend fun rows(type: StoredType, owner: Long) = rows(type, listOf(owner))

    private suspend fun rows(type: StoredType, owners: Collection<Long>): List<ReleaseRow> = when (type) {
        StoredType.MANGA -> queries.reviewManga(owners, ::ReleaseRow)
        StoredType.NOVELS -> queries.reviewNovel(owners, ::ReleaseRow)
    }.awaitAsList()

    suspend fun aliases(type: StoredType, owner: Long) = aliases(type, listOf(owner))

    private suspend fun aliases(type: StoredType, owners: Collection<Long>): Map<Long, Set<String>> = when (type) {
        StoredType.MANGA -> references.mangaAliases(owners, ::Pair)
        StoredType.NOVELS -> references.novelAliases(owners, ::Pair)
    }.awaitAsList().groupBy({ it.first }, { it.second }).mapValues { it.value.toSet() }

    suspend fun retained(type: StoredType, owner: Long): Boolean = when (type) {
        StoredType.MANGA -> queries.hasRetainedManga(owner)
        StoredType.NOVELS -> queries.hasRetainedNovel(owner)
    }.awaitAsOne()

    suspend fun checkTransfer(
        type: StoredType,
        owner: Long,
        recovery: Long,
        record: Chapter_relink,
        undo: Boolean,
    ): Long {
        val row = queries.transferOwner(recovery).awaitAsOne()
        val binding = record.binding(undo)
        check(releaseType(row.manga_key) == type && row.owner_id == owner && owner == record.owner_id)
        check(record.sequence == row.sequence && row.chapter_id == binding.id && row.name == binding.name)
        check(row.source == binding.source && row.title_address == binding.titleUrl)
        check(row.unavailable_at == binding.since)
        check(row.address == if (undo) record.old_address else record.new_address)
        return binding.id
    }

    suspend fun bind(type: StoredType, row: ReleaseRow): Long {
        row.recovery?.let { return it }
        return when (type) {
            StoredType.MANGA -> {
                val _ = queries.trackManga(row.owner, row.id)
                val _ = queries.bindManga(row.id)
                queries.findManga(row.id).awaitAsOne()
            }
            StoredType.NOVELS -> {
                val _ = queries.trackNovel(row.owner, row.id)
                val _ = queries.bindNovel(row.id)
                queries.findNovel(row.id).awaitAsOne()
            }
        }
    }

    private suspend fun address(type: StoredType, row: ReleaseRow, url: String, at: Long?) {
        val changes = when (type) {
            StoredType.MANGA -> queries.setMangaAddress(url, at, row.id, row.owner)
            StoredType.NOVELS -> queries.setNovelAddress(url, at, row.id, row.owner)
        }
        check(changes == 1L)
        // Undo can return a relinked release to retention after its correction changed or was cleared.
        if (at != null && (row.correction != null || row.savedSourceNumber != null)) {
            when (type) {
                StoredType.MANGA -> queries.rememberMangaSourceNumber(row.id)
                StoredType.NOVELS -> queries.rememberNovelSourceNumber(row.id)
            }
        }
        if (at == null && row.since != null && (row.decisions > 0L || row.savedSourceNumber != null)) {
            projectEdits(type, row, url)
        }
    }

    // A correction can predate edit revisions. Its original number still belongs to this release.
    private suspend fun projectEdits(type: StoredType, row: ReleaseRow, url: String) {
        val manga = type == StoredType.MANGA
        val edits = if (manga) {
            queries.retainedMangaEdits(row.id, ::Triple)
        } else {
            queries.retainedNovelEdits(row.id, ::Triple)
        }.awaitAsList()
        val source = row.savedSourceNumber
        val reset = edits.any { (field, cleared) -> field == "number" && cleared != 0L }
        with(db.chapter_number_overrideQueries) {
            when {
                reset && manga -> deleteManga(row.owner, url)
                reset -> deleteNovel(row.owner, url)
                source == null -> Unit
                manga -> upsertManga(row.owner, url, row.number, source)
                else -> upsertNovel(row.owner, url, row.number, source)
            }
        }
        val (_, cleared, value) = edits.singleOrNull { it.first == "copy" } ?: return
        with(db.chapter_copy_markQueries) {
            when {
                cleared != 0L && manga -> deleteManga(row.owner, url)
                cleared != 0L -> deleteNovel(row.owner, url)
                manga -> upsertManga(row.owner, url, value?.toLong())
                else -> upsertNovel(row.owner, url, value?.toLong())
            }
        }
    }

    suspend fun retain(type: StoredType, row: ReleaseRow, at: Long, confirm: Boolean): Long {
        check(row.since == null && row.pending == 0L)
        val recovery = bind(type, row)
        address(type, row, row.url, at)
        if (confirm) check(queries.confirm(recovery, row.owner, row.url, at) == 1L)
        return recovery
    }

    suspend fun recordDispute(id: Long, row: ReleaseRow, at: Long, name: String, number: Double) {
        check(db.chapter_disputeQueries.recordDispute(id, row.owner, row.url, at, name, number) == 1L)
    }

    private suspend fun moveEdits(type: StoredType, row: ReleaseRow, next: String) {
        if (row.url == next) return
        when (type) {
            StoredType.MANGA -> {
                val _ = queries.markMangaAddress(next, row.owner, row.url)
                val _ = queries.correctMangaAddress(next, row.owner, row.url)
            }
            StoredType.NOVELS -> {
                val _ = queries.markNovelAddress(next, row.owner, row.url)
                val _ = queries.correctNovelAddress(next, row.owner, row.url)
            }
        }
    }

    private suspend fun relabel(type: StoredType, row: ReleaseRow, state: ReleaseBinding) {
        val number = state.number ?: return
        val folded = chapterNameFold(state.name)
        val changed = when (type) {
            StoredType.MANGA -> queries.relabelManga(state.name, folded, number, row.id, row.owner)
            StoredType.NOVELS -> queries.relabelNovel(state.name, folded, number, state.raw, row.id, row.owner)
        }
        check(changed == 1L)
    }

    suspend fun link(
        type: StoredType,
        row: ReleaseRow,
        next: String,
        shadow: ReleaseRow?,
        batch: String,
        at: Long,
        hadAlias: Boolean,
        hidden: Boolean,
        file: FileBinding?,
        order: Long? = null,
        page: String? = null,
    ): Long {
        check(row.pending == 0L && (row.translated == 0L || next == row.url))
        val recovery = bind(type, row)
        if (shadow != null) {
            check(shadow.owner == row.owner && shadow.url == next && shadow.id != row.id && !shadow.protected)
            retain(type, shadow, at, confirm = false)
            val changed = when (type) {
                StoredType.MANGA -> queries.copyMangaPosition(shadow.id, row.owner, row.id)
                StoredType.NOVELS -> queries.copyNovelPosition(shadow.id, row.owner, row.id)
            }
            check(changed == 1L)
        }
        // Manual confirmation adopts the displayed listing too. Keep the old label in the
        // same undo record so reopening the title cannot immediately dispute it again.
        val replacement = shadow?.takeIf { it.name != row.name || it.number != row.number }
        suspend fun raw(release: ReleaseRow) = if (type == StoredType.NOVELS && replacement != null) {
            queries.novelRawNumber(release.id, row.owner).awaitAsOne().raw_chapter_number
        } else {
            null
        }
        val before = ReleaseBinding(
            row.id, row.source, row.titleUrl, row.name, row.since, row.confirmed != null, hadAlias, shadow?.id, hidden,
            number = replacement?.let { row.number }, raw = raw(row),
        )
        val after = before.copy(
            since = null,
            confirmed = false,
            name = replacement?.name ?: row.name,
            number = replacement?.let { row.correction ?: it.number },
            raw = replacement?.let { raw(it) },
        )
        relabel(type, row, after)
        val seq = row.moves + 1
        check(
            queries.remember(
                recovery, seq, batch, row.owner, row.url, next, before.encode(), after.encode(),
                file?.root, file?.from, file?.to, file?.proof,
            ) == 1L,
        )
        if (row.url != next) {
            when (type) {
                StoredType.MANGA -> references.putMangaAlias(row.id, row.url)
                StoredType.NOVELS -> references.putNovelAlias(row.id, row.url)
            }
            when (type) {
                StoredType.MANGA -> queries.forgetMangaAlias(row.id, next)
                StoredType.NOVELS -> queries.forgetNovelAlias(row.id, next)
            }
            moveEdits(type, row, next)
        }
        address(type, row, next, null)
        if (order != null) {
            val changed = when (type) {
                StoredType.MANGA -> queries.moveMangaOrder(order, row.id, row.owner)
                StoredType.NOVELS -> queries.moveNovelOrder(order, checkNotNull(page), row.id, row.owner)
            }
            check(changed == 1L)
        }
        return recovery
    }

    suspend fun undo(type: StoredType, row: ReleaseRow, record: Chapter_relink, shadow: ReleaseRow?) {
        val state = record.binding(previous = true)
        val expected = record.binding(false)
        val renamed = record.storage_root == null && compatibleReleaseNames(expected.name, row.name, corrected = false)
        check((if (renamed) expected.copy(name = row.name) else expected).matches(row))
        check(row.owner == record.owner_id && row.url == record.new_address)
        check(row.recovery == record.recovery_id && row.moves == record.sequence && state.displaced == shadow?.id)
        if (shadow != null) {
            check(shadow.owner == row.owner && shadow.url == row.url && shadow.since != null)
        }
        relabel(type, row, state)
        moveEdits(type, row, record.old_address)
        address(type, row, record.old_address, state.since)
        // Undo withdraws permission to repeat the automatic move. A previous absence remains
        // unconfirmed. For an active row, the rejected spelling is now a known former address.
        if (state.since == null && row.url != record.old_address) {
            // On A -> B -> A -> Undo the first move is current again. It must not be
            // treated as fresh permission to switch back to the link just rejected.
            if (record.sequence > 1) {
                val _ = queries.rejectReturn(record.recovery_id, record.sequence - 1, row.url)
            }
            when (type) {
                StoredType.MANGA -> references.putMangaAlias(row.id, row.url)
                StoredType.NOVELS -> references.putNovelAlias(row.id, row.url)
            }
        }
        if (!state.aliasExisted && record.old_address != row.url) {
            when (type) {
                StoredType.MANGA -> queries.forgetMangaAlias(row.id, record.old_address)
                StoredType.NOVELS -> queries.forgetNovelAlias(row.id, record.old_address)
            }
        }
        if (shadow != null) address(type, shadow, shadow.url, null)
    }

    suspend fun record(recovery: Long) = queries.undoRecord(recovery).awaitAsOneOrNull()

    suspend fun delete(type: StoredType, expected: ReleaseRow) {
        val since = checkNotNull(expected.since)
        check(expected.moves == 0L && expected.pending == 0L && expected.translated == 0L)
        val changes = when (type) {
            StoredType.MANGA -> queries.cleanupManga(expected.id, expected.owner, since)
            StoredType.NOVELS -> queries.cleanupNovel(expected.id, expected.owner, since)
        }
        check(changes == 1L)
    }
}
