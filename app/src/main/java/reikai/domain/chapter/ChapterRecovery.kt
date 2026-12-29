package reikai.domain.chapter

import dev.zacsweers.metro.Inject
import reikai.data.chapter.FileBinding
import reikai.data.chapter.ReleaseLedger
import reikai.data.chapter.ReleaseRow
import reikai.data.chapter.ReleaseTransfers
import reikai.domain.download.withChapterFiles
import reikai.domain.library.StoredType
import reikai.util.runCatchingCancellable
import tachiyomi.core.common.util.lang.withIOContext
import java.util.UUID

@Inject
class ChapterRecovery(
    private val ledger: ReleaseLedger,
    private val transfers: ReleaseTransfers,
    private val downloads: RecoveryDownloads,
    private val marks: HiddenChapterCarry,
    private val options: RecoveryOptions,
) {
    internal fun hidden(type: StoredType) = marks.sourceMarks(type)

    suspend fun pending(type: StoredType, owner: Long) = ledger.pending()
        .filter { it.first == type && it.second == owner }.mapTo(hashSetOf()) { it.third }

    suspend fun prepare(listing: RemoteListing): RemoteRefreshPlan = withIOContext {
        if (listing.missing.isEmpty() && !ledger.retained(listing.type, listing.owner) &&
            ledger.aliases(listing.type, listing.owner).isEmpty()
        ) {
            return@withIOContext RemoteRefreshPlan(emptyList(), emptyList(), listing.disputed)
        }
        val rows = ledger.rows(listing.type, listing.owner)
        resolve(listing, rows)
    }

    private suspend fun resolve(listing: RemoteListing, rows: List<ReleaseRow>): RemoteRefreshPlan {
        val type = listing.type
        if (rows.any { it.source != listing.source || it.titleUrl != listing.titleUrl }) throw ChapterRefreshDeferred()
        val aliases = ledger.aliases(type, listing.owner)
        val parked = if (rows.any { it.since != null }) {
            ledger.placeholders(type, listOf(listing.owner))
        } else {
            emptySet()
        }
        val plan = planRemoteRefresh(
            listing,
            rows.filterNot { it.id in parked }.map {
                RemoteEvidence(
                    it.id, it.url, it.name, it.number, it.groups, it.correction != null, it.since,
                    aliases[it.id].orEmpty(), it.confirmed != null,
                )
            },
        )
        if (plan.moves.isEmpty() && rows.none { it.pending != 0L }) return plan
        val byId = rows.associateBy { it.id }
        val review = plan.moves.count { it.from != it.to } > 1 && options.reviewMoves()
        val hidden = hidden(type)
        // Hidden marks are shared by source and URL. Do not expose a second visible spelling
        // or change another title's preferences while one of those marks is in effect.
        val (deferred, candidates) = plan.moves.partition {
            val row = byId.getValue(it.id)
            val marked = hidden(row.source, it.from) || hidden(row.source, it.to)
            row.pending != 0L || (it.from != it.to && marked)
        }
        val (blocked, allowed) = candidates.partition {
            val row = byId.getValue(it.id)
            (review && it.from != it.to) || row.translated != 0L || it.to in aliases[row.id].orEmpty()
        }
        if (deferred.isEmpty() && blocked.isEmpty() && rows.none { it.pending != 0L }) return plan
        // A bulk review must survive the next refresh. Present the new addresses as unread
        // and retain their predecessors without confirmation so expiry cannot decide for us.
        val waiting = blocked.filter { byId.getValue(it.id).since == null }
        return plan.copy(
            moves = allowed,
            retain = plan.retain.filter { byId.getValue(it.id).pending == 0L } +
                waiting.map { SyncedChapter(it.id, it.from) },
            blocked =
            plan.blocked + deferred.map { it.to } + blocked.filter { it.from == it.to }.map { it.to },
            review = waiting.mapTo(hashSetOf()) { it.id },
            keepUnread = plan.keepUnread + blocked.map { it.to },
        )
    }

    suspend fun <T> commit(listing: RemoteListing, plan: RemoteRefreshPlan, write: suspend () -> T): T {
        if (plan.moves.isEmpty() && plan.retain.isEmpty()) return write()
        return withIOContext {
            downloads.awaitReady(listing.type)
            withChapterFiles {
                val type = listing.type
                val owner = listing.owner
                val before = ledger.rows(type, owner)
                if (resolve(listing, before) != plan) throw ChapterRefreshDeferred()
                val rows = before.associateBy { it.id }
                val aliases = ledger.aliases(type, owner)
                // Only a partial write matching this release (or its destination) makes its file ambiguous.
                val folder = runCatchingCancellable { downloads.scan(type, owner, strict = false) }.getOrNull()
                val saved = plan.retain.associate { item ->
                    val row = rows.getValue(item.id)
                    row.id to runCatchingCancellable {
                        check(downloads.ready(type, row.id))
                        checkNotNull(folder).locate(row)
                    }
                }
                val moves = mutableMapOf<RemoteMove, FileBinding?>()
                val skipped = mutableListOf<RemoteMove>()
                for (move in plan.moves) {
                    val row = rows.getValue(move.id)
                    val result = runCatchingCancellable {
                        check(downloads.ready(type, row.id))
                        val download = checkNotNull(folder).locate(row)
                        if (download == null ||
                            move.from == move.to
                        ) {
                            null
                        } else {
                            folder.destination(row, move.to, download)
                        }
                    }
                    if (result.isSuccess) moves[move] = result.getOrNull() else skipped += move
                }
                val at = System.currentTimeMillis()
                val batch = UUID.randomUUID().toString()
                val pending = mutableListOf<Long>()
                val result = ledger.atomic {
                    if (ledger.rows(type, owner) != before ||
                        resolve(listing, before) != plan
                    ) {
                        throw ChapterRefreshDeferred()
                    }
                    for (item in plan.retain) {
                        val row = rows.getValue(item.id)
                        // Do not strand an offline copy if a storage provider is down. A conflicting
                        // live address must still be isolated so it cannot serve different content.
                        val evidence = saved.getValue(row.id)
                        if (evidence.isFailure && item.url !in listing.disputed) continue
                        val id = ledger.retain(type, row, at, item.url !in listing.disputed && item.id !in plan.review)
                        evidence.getOrNull()?.let { transfers.protect(id, it.root, it.path, it.proof) }
                    }
                    for ((move, file) in moves) {
                        val row = rows.getValue(move.id)
                        check(downloads.ready(type, row.id))
                        val id = ledger.link(
                            type, row, move.to, null, batch, at,
                            row.url in aliases[row.id].orEmpty(), false, file, move.order, move.page,
                        )
                        if (file != null) {
                            transfers.queue(id, row.moves + 1, file, undo = false)
                            pending += id
                        } else {
                            transfers.claims(id).forEach { transfers.release(it) }
                        }
                    }
                    write()
                }
                var moved = false
                try {
                    for (id in pending) {
                        if (runCatchingCancellable { downloads.transfer(type, owner, id, fresh = true) }.isSuccess) {
                            moved = true
                        }
                    }
                } finally {
                    if (moved) downloads.reindex(type)
                }
                options.notify(
                    type,
                    owner,
                    plan.retain.count { saved.getValue(it.id).isSuccess || it.url in listing.disputed },
                    listing.disputed.size + skipped.size + plan.review.size,
                    moves.size,
                )
                result
            }
        }
    }
}
