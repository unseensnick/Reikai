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
) {
    val downloaded get() = file != null
}

private fun ReleaseRow.local(type: StoredType) = when (type) {
    StoredType.MANGA -> source.toLongOrNull() == LocalSource.ID
    StoredType.NOVELS -> LocalNovelSource.isLocal(source)
}

private fun ReleaseRow.hidden(marked: (String, String) -> Boolean) = marked(source, url)

@Inject
class ChapterReview(
    private val ledger: ReleaseLedger,
    private val transfers: ReleaseTransfers,
    private val downloads: RecoveryDownloads,
    private val recovery: ChapterRecovery,
    private val purge: RecoveryPurge,
    private val options: RecoveryOptions,
) {
    fun moves(): Flow<List<RecentLink>> = ledger.observeMoves()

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
        val verified = found?.isSuccess == true && found.getOrNull() == file && row.translated == 0L &&
            !row.hidden(keys) && id !in ledger.displaced(type, owner)
        val sameAddress = rows.filter { it.url == row.url && it.id !in parked }
        val safe = verified && sameAddress.size == 1
        val candidates = if (verified) {
            val reserved = aliases.filterKeys { it != row.id }.values.flatten().toSet()
            val eligible = rows.filter {
                it.since == null && !it.protected && !it.hidden(keys) &&
                    it.id !in aliases && it.url !in reserved && it.groups == row.groups
            }
            eligible.filter {
                it.url == row.url || (safe && row.name.isNotBlank() && it.name == row.name)
            }.ifEmpty {
                // A link and subtitle can both change. Offer the reader a choice only
                // when no exact candidate exists. Never authorize an automatic move.
                eligible.filter {
                    safe && it.number == row.number && compatibleReleaseNames(row.name, it.name, row.edited)
                }
            }
        } else {
            emptyList()
        }
        val deletable = safe && row.moves == 0L && !row.edited && id !in aliases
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
                    check(!row.hidden(recovery.hidden(item.type)) && downloads.ready(item.type, row.id))
                    check(row.id !in ledger.displaced(item.type, row.owner))
                    check(row.id !in ledger.aliases(item.type, row.owner))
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
        check(if (restore) item.canRestore else target in item.candidates)
        val type = item.type
        val row = item.row
        val folder = downloads.scan(type, row.owner)
        check(downloads.ready(type, target.id))
        if (!restore) folder.ensureEmpty(target, item.file)
        val file = item.file?.let { folder.destination(row, target.url, it, target.id.takeUnless { restore }) }
        val id = ledger.atomic {
            val rows = ledger.rows(type, row.owner)
            check(rows.single { it.id == row.id } == row && rows.single { it.id == target.id } == target)
            if (restore) check(rows.none { it.id != row.id && it.url == row.url && it.since == null })
            check(downloads.ready(type, row.id) && downloads.ready(type, target.id))
            val keys = recovery.hidden(type)
            check(!row.hidden(keys) && !target.hidden(keys))
            val aliases = ledger.aliases(type, row.owner)
            check(
                (restore || target.id !in aliases) && aliases.none { (id, urls) ->
                    id != row.id && target.url in urls
                },
            )
            val id = ledger.link(
                type, row, target.url,
                target.takeUnless {
                    restore
                },
                UUID.randomUUID().toString(), System.currentTimeMillis(),
                row.url in aliases[row.id].orEmpty(), false, file,
            )
            if (file != null) {
                transfers.queue(id, row.moves + 1, file, undo = false)
            } else {
                transfers.claims(id).forEach { transfers.release(it) }
            }
            id
        }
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
        val row = current(move, pending = false)
        val id = checkNotNull(row.recovery)
        val type = move.type
        val record = checkNotNull(ledger.record(id))
        val prior = record.binding(true)
        val rows = ledger.rows(type, row.owner)
        val shadow = prior.displaced?.let { other -> rows.single { it.id == other } }
        check(row.translated == 0L && !row.hidden(recovery.hidden(type)))
        check(!recovery.hidden(type)(row.source, record.old_address))
        val parked = ledger.placeholders(type, listOf(row.owner))
        if (row.url != record.old_address) {
            check(rows.none { it.id != row.id && it.id !in parked && it.url == record.old_address })
        }
        check(shadow == null || downloads.ready(type, shadow.id))
        val folder = downloads.scan(type, row.owner)
        val saved = folder.locate(row)
        val file = if (record.storage_root != null) {
            check(
                saved != null && saved.root == record.storage_root && saved.path == record.new_path &&
                    saved.proof == record.proof,
            )
            val old = checkNotNull(record.old_path)
            folder.requireVacant(old)
            check(!downloads.files(type, saved.root).present(old))
            FileBinding(saved.root, saved.path, old, saved.proof)
        } else {
            check(
                saved == null || record.old_address == row.url ||
                    folder.destination(row, record.old_address, saved) == null,
            )
            null
        }
        ledger.atomic {
            check(current(move, pending = false) == row && ledger.rows(type, row.owner) == rows)
            ledger.undo(type, row, record, shadow)
            if (file != null) {
                transfers.queue(id, move.sequence, file, undo = true)
            } else {
                if (saved != null && prior.since != null) transfers.protect(id, saved.root, saved.path, saved.proof)
                ledger.forget(id, move.sequence)
            }
        }
        if (file != null) downloads.finish(type, row.owner, id, fresh = true)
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
                !row.protected && !row.local(type) && !row.hidden(keys) && row.id !in aliases &&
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
