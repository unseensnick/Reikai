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
import reikai.translate.TranslationLinks
import reikai.translate.around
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
    private val translationLinks: (() -> TranslationLinks)? = null,
) {
    fun moves(): Flow<List<RecentLink>> = kotlinx.coroutines.flow.combine(
        ledger.observeChanges(),
        ledger.observeMoves(),
    ) { changes, moves ->
        changes + moves
    }

    internal suspend fun batch(type: StoredType, owner: Long, action: ReviewAction): ReviewBatch = ready(type, owner) {
        val rows = ledger.rows(type, owner)
        val keys = recovery.hidden(type)
        val parked = ledger.placeholders(type, listOf(owner))
        val pending = rows.filter { it.since != null && it.id !in parked && it.pending == 0L && !it.hidden(keys) }
        val changes = when (action) {
            ReviewAction.UNDO -> {
                val byId = rows.associateBy { it.id }
                val moves = ledger.observeMoves().first().filter { it.type == type && it.owner == owner }
                moves.filterNot { it.pending || it.undoBlocked }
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
                    previewChapterLinks(old.keys.toList(), live.keys.toList(), rows.firstOrNull()?.titleUrl.orEmpty())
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
        return changing(type, owner) {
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
                if (!ready(row) || row.id in displaced || !touched.add(row.url)) return@changing false
                if (!runCatchingCancellable { folder.locate(row) == null }.getOrDefault(false)) return@changing false
                when (batch.action) {
                    ReviewAction.LINK -> {
                        check(row.since != null && target != null && target.since == null && move == null)
                        if (!ready(target) || counts[row.url] != 1 || counts[target.url] != 1 ||
                            target.url in reserved || !touched.add(target.url)
                        ) {
                            return@changing false
                        }
                        if (runCatchingCancellable { folder.ensureEmpty(target, null) }.isFailure) return@changing false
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
                            return@changing false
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
            options.hold(type, owner, settled = batch.changes.mapTo(hashSetOf()) { it.row.id }, waiting = emptyList())
            if (batch.action != ReviewAction.REMOVE) recovery.reconcileHidden(type, rows)
            true
        }
    }

    internal suspend fun apply(batch: ReviewBatch): Int {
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

    suspend fun decide(change: RecentLink, separate: Boolean) = changing(change.type, change.owner) {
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

    // As [locked], for what changes a link or removes a row
    private suspend fun <T> changing(type: StoredType, owner: Long, block: suspend () -> T): T =
        translationLinks.around(type, owner) { locked(type, owner, block) }

    // As [locked], once the saved queue is back: until then every chapter looks busy and offers no action
    private suspend fun <T> ready(type: StoredType, owner: Long, block: suspend () -> T): T {
        downloads.awaitReady(type)
        return locked(type, owner, block)
    }

    suspend fun inspect(type: StoredType, owner: Long, id: Long, since: Long): ReviewItem = ready(type, owner) {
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
        // Kept while the storage could not be read, so its file is recorded as its own now that it can
        val unclaimed = found?.getOrNull()?.takeIf {
            options.held(type, owner).any { it.id == id && it.at == since } &&
                transfers.claims(checkNotNull(row.recovery)).isEmpty()
        }
        if (unclaimed != null) {
            transfers.protect(checkNotNull(row.recovery), unclaimed.root, unclaimed.path, unclaimed.proof)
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
                aliases.none { (other, urls) -> other != row.id && row.url in urls } &&
                // Another edition with reading of its own can reserve the only names the file could take
                (
                    file == null || sameAddress.size == 1 || runCatchingCancellable {
                        restoring(type, row, downloads.scan(type, owner), file)
                    }.isSuccess
                    )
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

    suspend fun remove(item: ReviewItem, files: Boolean) = changing(item.type, item.row.owner) {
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
                options.hold(item.type, row.owner, settled = setOf(row.id), waiting = emptyList())
                if (retired != null) downloads.reindex(item.type)
            } finally {
                if (committed) retired?.finish() else retired?.restore()
            }
        }
    }

    /**
     * Unavailable rows that only held [row]'s link for a while, with no reading, marks, former link or file of their
     * own. Each reserves the name [row]'s file has to take.
     */
    private suspend fun emptyTwins(type: StoredType, row: ReleaseRow, folder: ReleaseFiles): List<ReleaseRow> {
        val keys = recovery.hidden(type)
        val displaced = ledger.displaced(type, row.owner)
        val aliases = ledger.aliases(type, row.owner)
        return ledger.rows(type, row.owner).filter {
            it.id != row.id && it.url == row.url && it.since != null && !it.protected && it.moves == 0L &&
                it.pending == 0L && it.id !in displaced && it.id !in aliases && !it.hidden(keys) &&
                !recovery.parkedHidden(type, it) && downloads.ready(type, it.id) &&
                runCatchingCancellable { folder.locate(it) == null }.getOrDefault(false)
        }
    }

    /** Where [saved] goes when [row] is listed again at its own link, and the rows forgotten to free that name. */
    private suspend fun restoring(
        type: StoredType,
        row: ReleaseRow,
        folder: ReleaseFiles,
        saved: VerifiedDownload,
    ): Pair<FileBinding?, List<ReleaseRow>> =
        runCatchingCancellable { folder.destination(row, row.url, saved) to emptyList<ReleaseRow>() }
            .getOrElse { refused ->
                val twins = emptyTwins(type, row, folder)
                if (twins.isEmpty()) throw refused
                folder.destination(row, row.url, saved, forgetting = twins.mapTo(hashSetOf()) { it.id }) to twins
            }

    suspend fun link(item: ReviewItem, target: ReleaseRow) = changing(item.type, item.row.owner) {
        validate(item)
        val restore = target == item.row
        check(if (restore) item.canRestore else target in item.targets)
        val type = item.type
        val row = item.row
        val folder = downloads.scan(type, row.owner)
        check(downloads.ready(type, target.id))
        if (!restore) folder.ensureEmpty(target, item.file)
        val (file, twins) = when {
            item.file == null -> null to emptyList()
            restore -> restoring(type, row, folder, item.file)
            else -> folder.destination(row, target.url, item.file, target.id) to emptyList()
        }
        val (before, id) = ledger.atomic {
            val rows = ledger.rows(type, row.owner)
            check(rows.single { it.id == row.id } == row && rows.single { it.id == target.id } == target)
            if (restore) check(rows.none { it.id != row.id && it.url == row.url && it.since == null })
            check(downloads.ready(type, row.id) && downloads.ready(type, target.id))
            check(rows.containsAll(twins) && twins.all { downloads.ready(type, it.id) })
            twins.forEach { ledger.delete(type, it) }
            val keys = recovery.hidden(type)
            check((!row.hidden(keys) || rows.any { it.since == null && it.url == row.url }) && !target.hidden(keys))
            val aliases = ledger.aliases(type, row.owner)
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
        // Decided by hand, so an undo of it is not linked again by the next refresh
        options.hold(type, row.owner, settled = setOf(row.id), waiting = emptyList())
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

    /** Startup retries on its own. Only the reader, by asking again, can [giveUp] a move that cannot finish. */
    suspend fun retry(move: RecentLink, giveUp: Boolean = false) = locked(move.type, move.owner) {
        val row = current(move, pending = true)
        downloads.finish(move.type, move.owner, checkNotNull(row.recovery), fresh = false, giveUp = giveUp)
    }

    suspend fun undo(move: RecentLink) = changing(move.type, move.owner) {
        check(!move.undoBlocked)
        val type = move.type
        val owner = move.owner
        val row = current(move, pending = false)
        val id = checkNotNull(row.recovery)
        val record = checkNotNull(ledger.record(id))
        val prior = record.binding(true)
        val rows = ledger.rows(type, owner)
        val shadow = prior.displaced?.let { other -> rows.single { it.id == other } }
        val hidden = recovery.hidden(type)
        check(row.since == null && record.sequence == move.sequence && record.batch == move.batch)
        check(prior.hidden || !row.hidden(hidden))
        check(prior.since != null || !hidden(row.source, record.old_address))
        check(shadow == null || downloads.ready(type, shadow.id))
        val holders = rows.filter { it.id != row.id && it.url == record.old_address }
        if (row.url != record.old_address) check(holders.none { it.since != null })
        val occupied = holders.any { it.since == null }
        val folder = downloads.scan(type, owner)
        val saved = folder.locate(row)
        // A file renamed, replaced or fetched since the move stays where it is.
        val moved = saved != null && saved.root == record.storage_root && saved.path == record.new_path &&
            saved.proof == record.proof
        val file = when {
            // A newer occupant keeps the address. Protect the original's file where it is.
            saved == null || occupied -> null
            moved -> {
                val old = checkNotNull(record.old_path)
                folder.requireVacant(old)
                check(!downloads.files(type, saved.root).present(old))
                FileBinding(saved.root, saved.path, old, saved.proof)
            }
            else -> null
        }
        ledger.atomic {
            check(current(move, pending = false) == row && ledger.rows(type, owner) == rows)
            // A file left in place is found by the title it was saved under.
            ledger.undo(type, row, record, shadow, occupied, keepTitle = saved != null && file == null)
            if (file != null) {
                transfers.queue(id, record.sequence, file, undo = true)
            } else {
                if (saved != null && (prior.since != null || occupied)) {
                    transfers.protect(id, saved.root, saved.path, saved.proof)
                }
                ledger.forget(id, record.sequence)
            }
        }
        options.hold(type, owner, settled = setOf(row.id), waiting = emptyList())
        recovery.reconcileHidden(type, rows)
        if (file != null) downloads.finish(type, owner, id, fresh = true)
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

    private suspend fun expire(type: StoredType, owner: Long, ids: Set<Long>, cutoff: Long, days: Int) = changing(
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
        if (expired.isEmpty()) return@changing
        ledger.atomic {
            check(ledger.rows(type, owner) == rows && ledger.aliases(type, owner) == aliases && options.days() == days)
            val hidden = recovery.hidden(type)
            for (row in expired) {
                if (!row.hidden(hidden) && downloads.ready(type, row.id)) ledger.delete(type, row)
            }
        }
    }
}
