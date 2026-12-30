package reikai.domain.chapter

import dev.zacsweers.metro.Inject
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import reikai.data.chapter.FileBinding
import reikai.data.chapter.RecentLink
import reikai.data.chapter.ReleaseLedger
import reikai.data.chapter.ReleaseRow
import reikai.data.chapter.ReleaseTransfers
import reikai.data.chapter.binding
import reikai.domain.library.StoredType
import reikai.domain.recovery.RecoveryPurge
import reikai.novel.local.LocalNovelSource
import reikai.util.runCatchingCancellable
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.source.local.LocalSource
import java.util.UUID

@ConsistentCopyVisibility
data class ReviewItem internal constructor(
    val type: StoredType,
    val row: ReleaseRow,
    val candidates: List<ReleaseRow>,
    val deletable: Boolean,
    val canRestore: Boolean,
    val protected: Boolean,
    val hasCopy: Boolean,
    internal val file: VerifiedDownload?,
    val others: List<ReleaseRow> = emptyList(),
) {
    val targets get() = candidates + others
    val downloaded get() = file != null
}

private fun ReleaseRow.local(type: StoredType) = when (type) {
    StoredType.MANGA -> source.toLongOrNull() == LocalSource.ID
    StoredType.NOVELS -> LocalNovelSource.isLocal(source)
}

private fun ReleaseRow.hidden(marked: (String, String) -> Boolean) = marked(source, url)

internal enum class ReviewAction { LINK, UNDO, REMOVE }

internal data class ReviewChange(val row: ReleaseRow, val target: ReleaseRow? = null, val move: RecentLink? = null)

internal data class ReviewBatch(
    val type: StoredType,
    val action: ReviewAction,
    val changes: List<ReviewChange>,
    val hasCopy: Boolean,
)

@Inject
class ChapterReview(
    private val ledger: ReleaseLedger,
    private val transfers: ReleaseTransfers,
    private val downloads: RecoveryDownloads,
    private val recovery: ChapterRecovery,
    private val purge: RecoveryPurge,
    private val options: RecoveryOptions,
) {
    fun moves(): Flow<List<RecentLink>> = kotlinx.coroutines.flow.combine(
        ledger.observeChanges(),
        ledger.observeMoves(),
    ) { changes, moves ->
        changes + undoLinks(moves, collapse = true)
    }

    // The list shows one action per chain. The bulk preview needs every affected
    // chapter, but must never offer a partial chain or an unfinished transfer.
    private fun undoLinks(moves: List<RecentLink>, collapse: Boolean): List<RecentLink> {
        val (batches, individual) = moves.partition { it.groupCount != null }
        val groups = batches.groupBy { Triple(it.type, it.owner, it.batch) }
        return individual + groups.values.flatMap { group ->
            val pending = group.filter { it.pending }
            when {
                group.size != group.first().groupCount || group.any { it.undoBlocked } ->
                    group.map { it.copy(undoBlocked = !it.pending) }
                pending.isNotEmpty() -> pending
                collapse -> listOf(group.first())
                else -> group
            }
        }
    }

    internal suspend fun batch(type: StoredType, owner: Long, action: ReviewAction): ReviewBatch = locked(type, owner) {
        val rows = ledger.rows(type, owner)
        val keys = recovery.hidden(type)
        val parked = ledger.placeholders(type, listOf(owner))
        val pending = rows.filter { it.since != null && it.id !in parked && it.pending == 0L && !it.hidden(keys) }
        val changes = when (action) {
            ReviewAction.UNDO -> {
                val byId = rows.associateBy { it.id }
                val moves = ledger.observeMoves().first().filter { it.type == type && it.owner == owner }
                undoLinks(moves, collapse = false).filterNot { it.pending || it.undoBlocked }
                    .mapNotNull { move -> byId[move.id]?.let { ReviewChange(it, move = move) } }
            }
            ReviewAction.REMOVE -> {
                val folder = downloads.scan(type, owner)
                val addresses = rows.groupingBy { it.url }.eachCount()
                val displaced = ledger.displaced(type, owner)
                pending.filter {
                    it.confirmed != null && !it.protected && !recovery.parkedHidden(type, it) && !it.local(type) &&
                        it.id !in displaced &&
                        addresses[it.url] == 1 && downloads.ready(type, it.id) &&
                        runCatchingCancellable { folder.locate(it) == null }.getOrDefault(false)
                }.map { ReviewChange(it) }
            }
            ReviewAction.LINK -> {
                val candidates = rows.filter { it.since == null }
                fun ReleaseRow.position() =
                    ChapterPosition(url, name, number, groups, ChapterMatch(exactNumber, volume, language))
                val old = pending.associateBy { it.position() }
                val live = candidates.associateBy { it.position() }
                val preview =
                    matchChapters(old.keys.toList(), live.keys.toList(), comparison = ChapterComparison.PREVIEW)
                preview.pairs.mapNotNull { (a, b) ->
                    val from = old.getValue(a)
                    val to = live.getValue(b)
                    if (from.url == to.url || to.hidden(keys) || to.pending != 0L ||
                        from.local(type)
                    ) {
                        return@mapNotNull null
                    }
                    ReviewChange(from, target = to)
                }
            }
        }
        ReviewBatch(type, action, changes, purge.hasCopy())
    }

    // A title-wide link change may involve thousands of releases. Plan independent edits from one
    // folder listing. File transfers and overlapping paths still need their individual journals.
    private suspend fun applyWithoutFiles(batch: ReviewBatch): Boolean {
        val type = batch.type
        val owner = batch.changes.first().row.owner
        return locked(type, owner) {
            val rows = ledger.rows(type, owner)
            val byId = rows.associateBy { it.id }
            val counts = rows.groupingBy { it.url }.eachCount()
            val aliases = ledger.aliases(type, owner)
            val reserved = aliases.values.flatten().toSet()
            val displaced = ledger.displaced(type, owner)
            val folder = downloads.scan(type, owner)
            val touched = hashSetOf<String>()
            val participants = mutableListOf<ReleaseRow>()
            val edits = mutableListOf<suspend () -> Unit>()
            val token = UUID.randomUUID().toString()
            val at = System.currentTimeMillis()
            val hidden = recovery.hidden(type)
            fun ready(row: ReleaseRow): Boolean {
                check(byId[row.id] == row && row.owner == owner)
                participants += row
                return row.pending == 0L && !row.local(type) && !row.hidden(hidden) &&
                    !recovery.parkedHidden(type, row) && downloads.ready(type, row.id)
            }
            for ((row, target, move) in batch.changes) {
                if (!ready(row) || row.id in displaced || !touched.add(row.url)) return@locked false
                if (!runCatchingCancellable { folder.locate(row) == null }.getOrDefault(false)) return@locked false
                when (batch.action) {
                    ReviewAction.LINK -> {
                        check(row.since != null && target != null && target.since == null && move == null)
                        if (!ready(target) || counts[row.url] != 1 || counts[target.url] != 1 ||
                            target.url in reserved || !touched.add(target.url)
                        ) {
                            return@locked false
                        }
                        if (runCatchingCancellable { folder.ensureEmpty(target, null) }.isFailure) return@locked false
                        edits.add {
                            val _ = ledger.link(
                                type, row, target.url, target, token, at,
                                row.url in aliases[row.id].orEmpty(), false, null,
                            )
                        }
                    }
                    ReviewAction.UNDO -> {
                        check(move != null && move.type == type && move.owner == owner && move.id == row.id)
                        val id = checkNotNull(row.recovery)
                        val record = checkNotNull(ledger.record(id))
                        check(
                            !move.pending && record.batch == move.batch && record.sequence == move.sequence &&
                                row.moves == move.sequence,
                        )
                        val prior = record.binding(true)
                        val shadow = prior.displaced?.let { byId.getValue(it) }
                        if (record.storage_root != null || prior.hidden || hidden(row.source, record.old_address) ||
                            (shadow != null && !ready(shadow)) || record.old_address in counts ||
                            !touched.add(record.old_address)
                        ) {
                            return@locked false
                        }
                        edits.add {
                            check(!recovery.hidden(type)(row.source, record.old_address))
                            ledger.undo(type, row, record, shadow)
                            ledger.forget(id, move.sequence)
                        }
                    }
                    ReviewAction.REMOVE -> {
                        check(row.since != null && row.confirmed != null && !row.protected && counts[row.url] == 1)
                        edits.add { ledger.delete(type, row) }
                    }
                }
            }
            if (batch.action == ReviewAction.REMOVE) {
                check(batch.hasCopy || !purge.hasCopy())
                check(purge.purge())
            }
            ledger.atomic {
                check(rows == ledger.rows(type, owner) && aliases == ledger.aliases(type, owner))
                check(displaced == ledger.displaced(type, owner))
                val marks = recovery.hidden(type)
                for (row in participants) {
                    check(downloads.ready(type, row.id) && !row.hidden(marks) && !recovery.parkedHidden(type, row))
                    row.recovery?.let { check(transfers.claims(it).isEmpty()) }
                }
                for (edit in edits) edit()
            }
            if (batch.action != ReviewAction.REMOVE) recovery.reconcileHidden(type, rows)
            true
        }
    }

    internal suspend fun apply(batch: ReviewBatch): Int {
        if (batch.action == ReviewAction.UNDO && batch.changes.any { it.move?.groupCount != null }) {
            val (grouped, single) = batch.changes.partition { it.move?.groupCount != null }
            val failed = if (single.isEmpty()) 0 else apply(batch.copy(changes = single))
            return failed + grouped.groupBy { checkNotNull(it.move).batch }.values.sumOf { group ->
                if (runCatchingCancellable { undo(checkNotNull(group.first().move)) }.isSuccess) 0 else group.size
            }
        }
        if (batch.changes.size > 1) {
            val applied = runCatchingCancellable { applyWithoutFiles(batch) }
                .getOrElse { return batch.changes.size }
            if (applied) return 0
        }
        // Check both endpoints again after the preview. Each move retains its own durable undo.
        return batch.changes.count { change ->
            runCatchingCancellable {
                val row = change.row
                if (change.move != null) {
                    undo(change.move)
                } else {
                    val item = inspect(batch.type, row.owner, row.id, checkNotNull(row.since))
                    check(item.row == row)
                    if (change.target != null) {
                        link(item, change.target)
                    } else {
                        check(!item.protected && !item.downloaded && (!item.hasCopy || batch.hasCopy))
                        remove(item, files = false)
                    }
                }
            }.isFailure
        }
    }

    suspend fun decide(change: RecentLink, separate: Boolean) = locked(change.type, change.owner) {
        val before = ledger.rows(change.type, change.owner)
        val row = before.single { it.id == change.id }
        val file = if (separate) {
            check(row.pending == 0L && downloads.ready(change.type, row.id))
            downloads.scan(change.type, change.owner).locate(row)
        } else {
            null
        }
        ledger.atomic {
            check(row == ledger.rows(change.type, change.owner).single { it.id == change.id })
            if (file != null) transfers.protect(checkNotNull(row.recovery), file.root, file.path, file.proof)
            ledger.decide(change, row, separate)
        }
        if (separate) recovery.reconcileHidden(change.type, before)
    }

    private suspend fun <T> locked(type: StoredType, owner: Long, block: suspend () -> T): T =
        withIOContext { downloads.withOwnerFiles(type, owner, block) }

    suspend fun inspect(type: StoredType, owner: Long, id: Long, since: Long): ReviewItem = locked(type, owner) {
        preview(type, owner, id, since)
    }

    private suspend fun preview(type: StoredType, owner: Long, id: Long, since: Long): ReviewItem {
        val rows = ledger.rows(type, owner)
        val parked = ledger.placeholders(type, listOf(owner))
        val row = rows.single { it.id == id && it.since == since && it.id !in parked }
        val keys = recovery.hidden(type)
        val aliases = ledger.aliases(type, owner)
        val ready = !row.local(type) && row.pending == 0L && downloads.ready(type, id)
        val found = if (ready) {
            runCatchingCancellable {
                val folder = downloads.scan(type, owner)
                try {
                    folder.locate(row)
                } catch (failure: Exception) {
                    if (failure is kotlinx.coroutines.CancellationException) throw failure
                    // A process death before a manual deletion committed leaves the original claim intact.
                    val claim = row.recovery?.let { transfers.claims(it).singleOrNull() } ?: throw failure
                    if (!downloads.reconcileClaim(type, row, claim)) throw failure
                    downloads.scan(type, owner).locate(row)
                }
            }
        } else {
            null
        }
        // A restored row and a matching filename are not proof of ownership.
        val file = found?.getOrNull()?.takeIf {
            row.recovery != null &&
                transfers.claims(checkNotNull(row.recovery)).size == 1
        }
        val occupied = rows.any { it.since == null && it.url == row.url }
        val verified = found?.isSuccess == true && found.getOrNull() == file &&
            (occupied || !row.hidden(keys)) && id !in ledger.displaced(type, owner)
        val sameAddress = rows.filter { it.url == row.url && it.id !in parked }
        val safe = verified && sameAddress.size == 1
        val eligible = if (verified) {
            rows.filter {
                it.since == null && it.pending == 0L && !it.hidden(keys)
            }
        } else {
            emptyList()
        }
        val exact = eligible.filter { row.name.isNotBlank() && it.name == row.name }
        val candidates = exact.ifEmpty { eligible.filter { it.url == row.url || it.number == row.number } }
        val suggested = candidates.mapTo(hashSetOf()) { it.id }
        val deletable = safe && !recovery.parkedHidden(type, row) && !row.edited && row.translated == 0L
        // After undoing a reversal both former editions may be retained. An explicit
        // choice can revive one without transferring state or deleting the other.
        val canRestore =
            verified && (row.confirmed == null || sameAddress.size > 1) && sameAddress.none { it.since == null } &&
                (sameAddress.size == 1 || sameAddress.none { it.edited || it.pending != 0L }) &&
                aliases.none { (other, urls) -> other != row.id && row.url in urls }
        return ReviewItem(
            type,
            row,
            candidates,
            deletable,
            canRestore,
            row.protected || row.hidden(keys),
            purge.hasCopy(),
            file,
            eligible.filterNot { it.id in suggested },
        )
    }

    private suspend fun validate(item: ReviewItem) {
        val row = item.row
        val current = preview(item.type, row.owner, row.id, checkNotNull(row.since))
        check(item == current)
    }

    suspend fun open(item: ReviewItem): OfflineRelease = locked(item.type, item.row.owner) {
        validate(item)
        val file = checkNotNull(item.file)
        OfflineRelease(
            downloads.files(item.type, file.root),
            file.path,
            file.proof,
            item.type,
            item.row.name,
            item.row.progress,
        )
    }

    suspend fun remove(item: ReviewItem, files: Boolean) = locked(item.type, item.row.owner) {
        check(item.deletable && files == item.downloaded)
        validate(item)
        val row = item.row
        check(purge.purge())
        val file = item.file
        val retired = file?.let { downloads.files(item.type, it.root).retire(it.path, it.proof) }
        withContext(NonCancellable) {
            var committed = false
            try {
                ledger.atomic {
                    check(ledger.rows(item.type, row.owner).single { it.id == row.id } == row)
                    check(
                        !recovery.parkedHidden(item.type, row) && !row.hidden(recovery.hidden(item.type)) &&
                            downloads.ready(item.type, row.id),
                    )
                    check(row.id !in ledger.displaced(item.type, row.owner))
                    if (file != null) {
                        val claim = transfers.claims(checkNotNull(row.recovery)).single()
                        check(
                            claim.relative_path == file.path && claim.storage_root == file.root &&
                                claim.proof == file.proof,
                        )
                        transfers.release(claim)
                    }
                    ledger.delete(item.type, row)
                }
                committed = true
                if (retired != null) downloads.reindex(item.type)
            } finally {
                if (committed) retired?.finish() else retired?.restore()
            }
        }
    }

    suspend fun link(item: ReviewItem, target: ReleaseRow) = locked(item.type, item.row.owner) {
        validate(item)
        val restore = target == item.row
        check(if (restore) item.canRestore else target in item.targets)
        val type = item.type
        val row = item.row
        val folder = downloads.scan(type, row.owner)
        check(downloads.ready(type, target.id))
        if (!restore) folder.ensureEmpty(target, item.file)
        val file = item.file?.let { folder.destination(row, target.url, it, target.id.takeUnless { restore }) }
        val (before, id) = ledger.atomic {
            val rows = ledger.rows(type, row.owner)
            check(rows.single { it.id == row.id } == row && rows.single { it.id == target.id } == target)
            if (restore) check(rows.none { it.id != row.id && it.url == row.url && it.since == null })
            check(downloads.ready(type, row.id) && downloads.ready(type, target.id))
            val keys = recovery.hidden(type)
            check((!row.hidden(keys) || rows.any { it.since == null && it.url == row.url }) && !target.hidden(keys))
            val aliases = ledger.aliases(type, row.owner)
            check(
                aliases.none { (id, urls) ->
                    id != row.id && id != target.id && target.url in urls
                },
            )
            val id = ledger.link(
                type, row, target.url,
                target.takeUnless {
                    restore
                },
                UUID.randomUUID().toString(), System.currentTimeMillis(),
                row.url in aliases[row.id].orEmpty(), recovery.parkedHidden(type, row), file,
            )
            if (file != null) {
                transfers.queue(id, row.moves + 1, file, undo = false)
            } else {
                transfers.claims(id).forEach { transfers.release(it) }
            }
            rows to id
        }
        recovery.reconcileHidden(type, before)
        if (file != null) downloads.finish(type, row.owner, id, fresh = true)
    }

    private suspend fun current(move: RecentLink, pending: Boolean): ReleaseRow {
        val row = ledger.rows(move.type, move.owner).single { it.id == move.id }
        val record = checkNotNull(ledger.record(checkNotNull(row.recovery)))
        check(record.batch == move.batch && record.sequence == move.sequence && row.moves == move.sequence)
        check((row.pending != 0L) == pending && move.pending == pending && downloads.ready(move.type, row.id))
        return row
    }

    suspend fun retry(move: RecentLink) = locked(move.type, move.owner) {
        val row = current(move, pending = true)
        downloads.finish(move.type, move.owner, checkNotNull(row.recovery), fresh = false)
    }

    suspend fun undo(move: RecentLink) = locked(move.type, move.owner) {
        val type = move.type
        val owner = move.owner
        check(!move.undoBlocked)
        val selected = current(move, pending = false)
        val group = move.groupCount
        val rows = ledger.rows(type, owner)
        val byId = rows.associateBy { it.id }
        val records = if (group == null) {
            listOf(checkNotNull(ledger.record(checkNotNull(selected.recovery))))
        } else {
            ledger.groupedRecords(type, owner, move.batch).also { check(it.size == group) }
        }
        val members = records.associateBy { it.binding(true).id }
        val active = rows.filter { it.since == null }.associateBy { it.url }
        val parked = if (group == null) ledger.placeholders(type, listOf(owner)) else emptySet()
        val shifting = mutableListOf<ReleaseRow>()
        val entering = mutableMapOf<ReleaseRow, VerifiedDownload?>()
        fun staysOccupied(url: String) = active[url]?.let { it.id !in members && it !in entering } == true
        val leaving = mutableListOf<ReleaseRow>()
        val folder = downloads.scan(type, owner)
        val hidden = recovery.hidden(type)
        val files = mutableMapOf<Long, FileBinding>()
        val retained = mutableMapOf<Long, VerifiedDownload>()
        for ((key, record) in members) {
            val row = byId.getValue(key)
            val prior = record.binding(true)
            check(row.since == null && row.recovery == record.recovery_id && row.moves == record.sequence)
            check(record.batch == move.batch && row.pending == 0L && downloads.ready(type, key))
            check(prior.hidden || !row.hidden(hidden))
            check(prior.since != null || !hidden(row.source, record.old_address))
            prior.displaced?.let { check(downloads.ready(type, it)) }
            val slot = prior.slot
            if (slot != null) {
                shifting += row
                val occupant = active[record.old_address]?.takeUnless { it.id in members }
                check(occupant?.id == slot.inserted)
                if (occupant != null) {
                    check(occupant.pending == 0L && downloads.ready(type, occupant.id))
                    if (!occupant.protected) entering[occupant] = folder.locate(occupant)
                }
                slot.removed?.let { id ->
                    val old = byId.getValue(id)
                    check(old.since == slot.removedAt && old.url == record.new_address && old.pending == 0L)
                    check(!recovery.parkedHidden(type, old) && downloads.ready(type, id))
                    val _ = folder.locate(old)
                    leaving += old
                }
            } else if (prior.since == null && row.url != record.old_address) {
                check(rows.none { it.id != row.id && it.id !in parked && it.url == record.old_address })
            }
            val saved = folder.locate(row)
            if (record.storage_root != null) {
                check(
                    saved != null && saved.root == record.storage_root && saved.path == record.new_path &&
                        saved.proof == record.proof,
                )
            }
            if (saved == null) continue
            if (staysOccupied(record.old_address)) {
                // A protected arrival keeps its link. Keep the parked copy at its
                // verified path instead of scheduling a transfer to that link.
                retained[key] = saved
            } else if (record.storage_root != null) {
                val old = checkNotNull(record.old_path)
                folder.requireVacant(old)
                check(!downloads.files(type, saved.root).present(old))
                files[key] = FileBinding(saved.root, saved.path, old, saved.proof)
            } else {
                check(record.old_address == row.url || folder.destination(row, record.old_address, saved) == null)
                if (prior.since != null) retained[key] = saved
            }
        }
        ledger.atomic {
            check(current(move, pending = false) == selected && ledger.rows(type, owner) == rows)
            val staged = if (shifting.isEmpty()) {
                byId
            } else {
                // Both ends of every move must be free before the first link returns.
                val participants = shifting + entering.keys
                check((participants + leaving).all { downloads.ready(type, it.id) })
                ledger.stage(type, participants, System.currentTimeMillis())
                ledger.rows(type, owner).associateBy { it.id }
            }
            for ((arrival, saved) in entering) {
                if (saved != null) {
                    val id = checkNotNull(staged.getValue(arrival.id).recovery)
                    transfers.protect(id, saved.root, saved.path, saved.proof)
                }
            }
            for ((key, record) in members) {
                val row = staged.getValue(key)
                val id = record.recovery_id
                val shadow = record.binding(true).displaced?.let(byId::getValue)
                ledger.undo(type, row, record, shadow, staysOccupied(record.old_address))
                val file = files[key]
                if (file != null) {
                    transfers.queue(id, record.sequence, file, undo = true)
                } else {
                    retained[key]?.let { transfers.protect(id, it.root, it.path, it.proof) }
                    ledger.forget(id, record.sequence)
                }
            }
            for (row in leaving) ledger.reactivate(type, staged.getValue(row.id))
        }
        recovery.reconcileHidden(type, rows)
        for (key in files.keys) downloads.finish(type, owner, members.getValue(key).recovery_id, fresh = true)
    }

    suspend fun maintain() {
        val _ = runCatchingCancellable {
            val pending = ledger.pending()
            if (pending.isNotEmpty()) {
                pending.map { it.first }.distinct().forEach { downloads.awaitReady(it) }
                moves().first().filter { it.pending }.forEach { move ->
                    val _ = runCatchingCancellable { retry(move) }
                }
            }
            val days = options.days()
            if (days <= 0) return@runCatchingCancellable
            val cutoff = System.currentTimeMillis() - days * 86_400_000L
            val due = ledger.expired(cutoff)
            due.keys.map { it.first }.distinct().forEach { downloads.awaitReady(it) }
            for ((entry, candidates) in due) {
                val _ = runCatchingCancellable { expire(entry.first, entry.second, candidates.toSet(), cutoff, days) }
            }
        }
    }

    private suspend fun expire(type: StoredType, owner: Long, ids: Set<Long>, cutoff: Long, days: Int) = locked(
        type,
        owner,
    ) {
        val rows = ledger.rows(type, owner)
        val folder = downloads.scan(type, owner)
        val aliases = ledger.aliases(type, owner)
        val displaced = ledger.displaced(type, owner)
        val unique = rows.groupingBy { it.url }.eachCount()
        val keys = recovery.hidden(type)
        val expired = rows.filter { row ->
            row.id in ids && row.since != null && row.since == row.confirmed && checkNotNull(row.since) <= cutoff &&
                !row.protected && !recovery.parkedHidden(type, row) && !row.local(type) && !row.hidden(keys) &&
                (row.id !in aliases || row.moves > 0L) &&
                row.id !in displaced && unique[row.url] == 1 && downloads.ready(type, row.id) &&
                runCatchingCancellable { folder.locate(row) == null }.getOrDefault(false)
        }
        if (expired.isEmpty()) return@locked
        ledger.atomic {
            check(ledger.rows(type, owner) == rows && ledger.aliases(type, owner) == aliases && options.days() == days)
            val hidden = recovery.hidden(type)
            for (row in expired) {
                if (!row.hidden(hidden) && downloads.ready(type, row.id)) ledger.delete(type, row)
            }
        }
    }
}
