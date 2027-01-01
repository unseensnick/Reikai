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

    // A displaced target shares its URL with the active release, including URL-based edits.
    internal val activity get() = read || bookmark || progress != 0L || visits != 0L || sessions != 0L ||
        extra != 0L || decisions != 0L || pending != 0L || retainedCorrection
    internal val hasOwnState get() = activity || moves != 0L || translated != 0L
    val protected get() = activity || edited || translated != 0L

    /** The release itself, whatever was read of it. */
    fun apartFromReading() = copy(
        read = false,
        bookmark = false,
        progress = 0L,
        visits = 0L,
        sessions = 0L,
        decisions = 0L,
        extra = 0L,
    )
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
    val targetCorrected: Boolean = false,
    val targetMarked: Boolean = false,
    // The displaced chapter had its own reading when it was linked, and that was merged.
    val targetStarted: Boolean = false,
) {
    fun encode() = Json.encodeToString(serializer(), this).encodeToByteArray()

    fun matches(row: ReleaseRow) = isFor(row) && row.name == name && (number == null || number == row.number)

    /** The recorded release itself. Its title and number stay the source's and the reader's to change. */
    fun isFor(row: ReleaseRow) =
        row.id == id && row.source == source && row.titleUrl == titleUrl && row.since == since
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
    val previousName: String? = null,
    val changedAt: Long? = null,
    val undoBlocked: Boolean = false,
)

private fun releaseType(manga: String?) = if (manga == null) StoredType.NOVELS else StoredType.MANGA

@Inject
class ReleaseLedger(private val db: Database) {
    val queries = db.release_lifecycleQueries
    private val references = db.release_referenceQueries

    suspend fun <T> atomic(block: suspend () -> T): T = db.transactionWithResult { block() }

    /** The chapters holding a decision a link would undo or leave behind: all but being read or bookmarked. */
    suspend fun decided(type: StoredType, owner: Long): Set<Long> {
        fun decision(id: Long, field: String, cleared: Long, value: String?, origin: String, revision: Long) =
            id to !(field in setOf("read", "bookmark") && cleared == 0L && value == "1")
        return when (type) {
            StoredType.MANGA -> references.mangaDecisions(listOf(owner), ::decision)
            StoredType.NOVELS -> references.novelDecisions(listOf(owner), ::decision)
        }.awaitAsList().mapNotNullTo(hashSetOf()) { (id, decided) -> id.takeIf { decided } }
    }

    fun observeMoves() = queries.moves { manga, owner, id, title, name, pending, seq, batch, current ->
        // Only an active release at the recorded destination can be undone.
        RecentLink(
            releaseType(manga), owner, id, title.orEmpty(), name.orEmpty(), pending != null, seq, batch,
            undoBlocked = pending == null && current == 0L,
        )
    }.asFlow().map { it.awaitAsList() }.flowOn(Dispatchers.IO)

    private val labels = db.chapter_disputeQueries

    fun observeChanges() = labels.labelChanges { manga, owner, id, title, name, previous, at, key ->
        RecentLink(releaseType(manga), owner, id, title.orEmpty(), name.orEmpty(), false, key, "", previous, at)
    }.asFlow().map { it.awaitAsList() }.flowOn(Dispatchers.IO)

    suspend fun rememberLabel(type: StoredType, row: ReleaseRow, next: String, at: Long) {
        val raw = if (type ==
            StoredType.NOVELS
        ) {
            queries.novelRawNumber(row.id, row.owner).awaitAsOne().raw_chapter_number
        } else {
            null
        }
        val key = bind(type, row)
        if (labels.labelForReview(key).awaitAsOneOrNull()?.previous_name == next) {
            check(labels.forgetLabel(key) == 1L)
            return
        }
        val _ = labels.rememberLabel(key, row.url, row.name, row.originalNumber ?: row.number, raw, at)
    }

    /** A volume and number a backup supplied described the name the source has just replaced. */
    suspend fun forgetLabelFacts(type: StoredType, row: ReleaseRow) {
        val _ = when (type) {
            StoredType.MANGA -> references.forgetMangaLabelFacts(row.id)
            StoredType.NOVELS -> references.forgetNovelLabelFacts(row.id)
        }
    }

    suspend fun decide(change: RecentLink, row: ReleaseRow, separate: Boolean) {
        val key = checkNotNull(row.recovery)
        val prior = labels.labelForReview(key).awaitAsOne()
        check(
            row.id == change.id && row.since == null && row.name == change.name && key == change.sequence &&
                row.url == prior.address && prior.previous_name == change.previousName &&
                prior.changed_at == change.changedAt,
        )
        if (separate) {
            val type = change.type
            val at = System.currentTimeMillis()
            val sourceNumber = row.originalNumber ?: row.number
            retain(
                type,
                row.copy(
                    originalNumber = prior.previous_number.takeIf {
                        row.correction != null
                    },
                ),
                at,
                confirm = false,
            )
            recordDispute(key, row, at, row.name, sourceNumber)
            detachMarks(type, row)
            when (type) {
                StoredType.MANGA -> check(labels.separateManga(sourceNumber, row.id) == 1L)
                StoredType.NOVELS -> check(labels.separateNovel(sourceNumber, row.id) == 1L)
            }
            relabel(
                type,
                row,
                ReleaseBinding(
                    row.id, row.source, row.titleUrl, prior.previous_name, at,
                    false, false, null, false, row.correction ?: prior.previous_number, prior.previous_raw,
                ),
            )
        }
        check(labels.forgetLabel(key) == 1L)
    }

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
                // By the release, as a later title is no other chapter; what the source lists there is checked after
                if (expected.copy(since = row.since).isFor(row) && expected.displaced == null) {
                    put(row.id, move.old_address)
                }
            }
        }
    }

    /** Older backups know only a URL. A contiguous chain of permitted local repairs
     * can vouch for it, never an imported alias or a link the reader undid. */
    suspend fun repairHistory(type: StoredType, owner: Long, rows: List<ReleaseRow>) =
        predecessors(type, owner, rows) { expected, row -> expected.matches(row) }

    /** Refresh already checks the current labels. A prior subtitle is not a change of owner. */
    suspend fun returnLinks(type: StoredType, owner: Long, rows: List<ReleaseRow>) =
        predecessors(type, owner, rows) { expected, row ->
            expected.id == row.id && expected.source == row.source &&
                expected.titleUrl == row.titleUrl
        }

    private suspend fun predecessors(
        type: StoredType,
        owner: Long,
        rows: List<ReleaseRow>,
        accepts: (ReleaseBinding, ReleaseRow) -> Boolean,
    ): Map<Long, Set<String>> {
        val moves = queries.permittedMoves(owner, type == StoredType.MANGA).awaitAsList().groupBy { it.recovery_id }
        return buildMap {
            for (row in rows) {
                if (row.since != null || row.pending != 0L) continue
                val path = moves[row.recovery] ?: continue
                val links = path.sortedByDescending { it.sequence }.mapNotNull { move ->
                    val expected = move.binding(false)
                    if (expected.displaced != null || !accepts(expected, row)) return@mapNotNull null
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

    suspend fun displaced(type: StoredType, owners: Collection<Long>): Set<Long> = readInChunks(owners) { ids ->
        db.download_releaseQueries.downloadRelinks(ids, type == StoredType.MANGA).awaitAsList()
            .mapNotNull { it.binding(true).displaced }
    }.toSet()

    /** A displaced target is local undo state, its reading merged when it was linked. */
    suspend fun placeholders(type: StoredType, owners: Collection<Long>): Set<Long> = readInChunks(owners) { ids ->
        val links = db.download_releaseQueries.downloadRelinks(ids, type == StoredType.MANGA).awaitAsList()
        val expected = links.mapNotNull { link ->
            val state = link.binding(true)
            state.displaced?.let { id -> link.owner_id to (id to (link.new_address to state.targetStarted)) }
        }.groupBy({ it.first }, { it.second })
        if (expected.isEmpty()) return@readInChunks emptyList()
        val targets = expected.mapValues { it.value.toMap() }
        val claimed = queries.claimedRecoveries(expected.keys, type == StoredType.MANGA).awaitAsList().toSet()
        rows(type, expected.keys).mapNotNull { row ->
            row.id.takeIf {
                val (address, started) = targets[row.owner]?.get(row.id) ?: return@mapNotNull null
                row.since != null && row.url == address && row.confirmed == null && row.translated == 0L &&
                    (started || !row.hasOwnState) && row.recovery != null && row.recovery !in claimed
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

    private suspend fun address(
        type: StoredType,
        row: ReleaseRow,
        url: String,
        at: Long?,
        keepsNumber: Boolean = false,
        keepsMark: Boolean = false,
    ) {
        // A pre-upgrade mark belongs to the original release even if its URL is recycled.
        // Capture it while the row is still active. Never restamp an existing decision.
        if (at != null && row.marked != null && edits(type, row).none { it.first == "copy" }) {
            references.ensureWriter()
            db.recordReleaseEdit(type, row.owner, row.url, "copy", row.group?.toString(), cleared = false)
        }
        db.moveReleaseTranslation(type, row, url, at)
        val changes = when (type) {
            StoredType.MANGA -> queries.setMangaAddress(url, at, row.id, row.owner)
            StoredType.NOVELS -> queries.setNovelAddress(url, at, row.id, row.owner)
        }
        check(changes == 1L)
        // Undo can return a relinked release to retention after its correction changed or was cleared.
        if (at != null && (row.correction != null || row.savedSourceNumber != null)) {
            when (type) {
                StoredType.MANGA -> queries.rememberMangaSourceNumber(row.id, row.originalNumber)
                StoredType.NOVELS -> queries.rememberNovelSourceNumber(row.id, row.originalNumber)
            }
        }
        if (at == null && row.since != null && (row.decisions > 0L || row.savedSourceNumber != null)) {
            projectEdits(type, row, url, keepsNumber, keepsMark)
        }
    }

    private suspend fun edits(type: StoredType, row: ReleaseRow) = when (type) {
        StoredType.MANGA -> queries.retainedMangaEdits(row.id, ::Triple)
        StoredType.NOVELS -> queries.retainedNovelEdits(row.id, ::Triple)
    }.awaitAsList()

    // A correction can predate edit revisions. Its original number still belongs to this release.
    // [keepsNumber] is for a correction made at [url] itself, which one cleared on this release must not take along,
    // and [keepsMark] for a copy mark made there.
    private suspend fun projectEdits(
        type: StoredType,
        row: ReleaseRow,
        url: String,
        keepsNumber: Boolean,
        keepsMark: Boolean,
    ) {
        val manga = type == StoredType.MANGA
        val edits = edits(type, row)
        val source = row.savedSourceNumber
        val reset = edits.any { (field, cleared) -> field == "number" && cleared != 0L }
        with(db.chapter_number_overrideQueries) {
            when {
                reset && keepsNumber -> Unit
                reset && manga -> deleteManga(row.owner, url)
                reset -> deleteNovel(row.owner, url)
                source == null -> Unit
                manga -> upsertManga(row.owner, url, row.number, source)
                else -> upsertNovel(row.owner, url, row.number, source)
            }
        }
        if (keepsMark) return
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

    // Only the active release projects its stored decisions onto URL-based extension tables.
    suspend fun detachMarks(type: StoredType, row: ReleaseRow, correction: Boolean = true, mark: Boolean = true) {
        if (!row.edited) return
        val manga = type == StoredType.MANGA
        if (correction) {
            val _ = with(db.chapter_number_overrideQueries) {
                if (manga) deleteManga(row.owner, row.url) else deleteNovel(row.owner, row.url)
            }
        }
        if (mark) {
            val _ = with(db.chapter_copy_markQueries) {
                if (manga) deleteManga(row.owner, row.url) else deleteNovel(row.owner, row.url)
            }
        }
    }

    private suspend fun moveEdits(type: StoredType, row: ReleaseRow, next: String, binding: ReleaseBinding) {
        if (row.url == next) return
        val _ = labels.followLabel(next, binding.id, type == StoredType.MANGA)
        when (type) {
            StoredType.MANGA -> {
                if (row.marked != null && !binding.targetMarked) queries.markMangaAddress(next, row.owner, row.url)
                if (row.correction != null &&
                    !binding.targetCorrected
                ) {
                    queries.correctMangaAddress(next, row.owner, row.url)
                }
            }
            StoredType.NOVELS -> {
                if (row.marked != null && !binding.targetMarked) queries.markNovelAddress(next, row.owner, row.url)
                if (row.correction != null &&
                    !binding.targetCorrected
                ) {
                    queries.correctNovelAddress(next, row.owner, row.url)
                }
            }
        }
    }

    private suspend fun relabel(type: StoredType, row: ReleaseRow, state: ReleaseBinding) {
        val number = if (row.correction != null) row.number else state.number ?: return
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
        newName: String? = null,
        newNumber: Double? = null,
        newRaw: Double? = null,
    ): Long {
        check(row.pending == 0L)
        val recovery = bind(type, row)
        if (shadow != null) {
            check(shadow.owner == row.owner && shadow.url == next && shadow.id != row.id && shadow.pending == 0L)
            retain(type, shadow, at, confirm = false)
            when (type) {
                StoredType.MANGA -> check(labels.mergeMangaReading(shadow.id, row.id) == 1L)
                StoredType.NOVELS -> check(labels.mergeNovelReading(shadow.id, row.id) == 1L)
            }
            val changed = when (type) {
                StoredType.MANGA -> queries.copyMangaPosition(shadow.id, row.owner, row.id)
                StoredType.NOVELS -> queries.copyNovelPosition(shadow.id, row.owner, row.id)
            }
            check(changed == 1L)
            // Grouped statements, which run only when awaited
            when (type) {
                StoredType.MANGA -> {
                    val _ = labels.mergeMangaHistory(row.id, shadow.id).await()
                    val _ = db.reading_sessionQueries.moveManga(row.id, shadow.id).await()
                }
                StoredType.NOVELS -> {
                    val _ = labels.mergeNovelHistory(row.id, shadow.id).await()
                    val _ = db.reading_sessionQueries.moveNovel(row.id, shadow.id).await()
                }
            }
        }
        // Persist the same source label that a second refresh will see. A manual
        // correction stays on its owner, even when the source changes its number.
        val name = shadow?.name ?: newName ?: row.name
        val number = if (row.correction != null || row.savedSourceNumber != null) {
            row.number
        } else {
            shadow?.number ?: newNumber ?: row.number
        }
        val relabelled = name != row.name || number != row.number
        suspend fun raw(release: ReleaseRow) = if (type == StoredType.NOVELS && relabelled) {
            queries.novelRawNumber(release.id, row.owner).awaitAsOne().raw_chapter_number
        } else {
            null
        }
        val before = ReleaseBinding(
            row.id, row.source, row.titleUrl, row.name, row.since, row.confirmed != null, hadAlias, shadow?.id, hidden,
            number = row.number.takeIf { relabelled }, raw = raw(row),
            targetCorrected = shadow?.correction != null,
            targetMarked = shadow?.marked != null,
            targetStarted = shadow != null && (shadow.activity || shadow.moves != 0L),
        )
        val after = before.copy(
            since = null,
            confirmed = false,
            name = name,
            number = number.takeIf { relabelled },
            raw = when {
                !relabelled -> null
                shadow != null -> raw(shadow)
                else -> newRaw
            },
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
            moveEdits(type, row, next, before)
        }
        address(
            type,
            row,
            next,
            null,
            keepsNumber = shadow?.correction != null,
            keepsMark = shadow?.marked != null,
        )
        if (order != null) {
            val changed = when (type) {
                StoredType.MANGA -> queries.moveMangaOrder(order, row.id, row.owner)
                StoredType.NOVELS -> queries.moveNovelOrder(order, checkNotNull(page), row.id, row.owner)
            }
            check(changed == 1L)
        }
        return recovery
    }

    suspend fun undo(
        type: StoredType,
        row: ReleaseRow,
        record: Chapter_relink,
        shadow: ReleaseRow?,
        occupied: Boolean = false,
        keepTitle: Boolean = false,
    ) {
        val state = record.binding(previous = true)
        check(record.binding(false).isFor(row))
        check(row.owner == record.owner_id && row.url == record.new_address)
        check(row.recovery == record.recovery_id && row.moves == record.sequence && state.displaced == shadow?.id)
        if (shadow != null) {
            check(shadow.owner == row.owner && shadow.url == row.url && shadow.since != null)
        }
        when (type) {
            StoredType.MANGA -> queries.forgetMangaSuppliedNumber(row.id, row.owner)
            StoredType.NOVELS -> queries.forgetNovelRawNumber(row.id, row.owner)
        }
        if (state.number != null && !keepTitle) relabel(type, row, state)
        if (occupied && row.url != record.old_address) {
            val _ = labels.followLabel(record.old_address, row.id, type == StoredType.MANGA)
            detachMarks(type, row, correction = !state.targetCorrected, mark = !state.targetMarked)
        } else {
            moveEdits(type, row, record.old_address, state)
        }
        val since = state.since ?: if (occupied) System.currentTimeMillis() else null
        // Undo may close a longer cycle. Withdraw the permission that actually names
        // the rejected destination before changing the live address used for lookup.
        if (state.since == null && row.url != record.old_address && record.sequence > 1) {
            val prior = db.download_releaseQueries.verifiedDownloadMoves(
                row.id,
                row.owner,
                row.source,
                type == StoredType.MANGA,
                row.url,
            ).awaitAsList().firstOrNull { it.old_address == row.url }
            if (prior != null) {
                val _ = queries.rejectReturn(record.recovery_id, prior.sequence, row.url)
            }
        }
        // A mark or correction made at the link the undo leaves belongs to the chapter there
        val own = row.copy(
            marked = row.marked.takeUnless { state.targetMarked },
            correction = row.correction.takeUnless { state.targetCorrected },
        )
        address(type, own, record.old_address, since)
        if (state.since == null && row.url != record.old_address) {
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
        check(expected.pending == 0L && expected.translated == 0L)
        val changes = when (type) {
            StoredType.MANGA -> queries.cleanupManga(expected.id, expected.owner, since)
            StoredType.NOVELS -> queries.cleanupNovel(expected.id, expected.owner, since)
        }
        check(changes == 1L)
    }
}
