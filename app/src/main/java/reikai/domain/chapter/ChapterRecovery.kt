package reikai.domain.chapter

import dev.zacsweers.metro.Inject
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import reikai.data.chapter.FileBinding
import reikai.data.chapter.ReleaseLedger
import reikai.data.chapter.ReleaseRow
import reikai.data.chapter.ReleaseTransfers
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
        val former = if (aliases.isNotEmpty() && listing.complete && listing.arrivals.isNotEmpty()) {
            // Ordinary additions after a host change need no move history.
            val incoming = listing.arrivals.mapTo(hashSetOf()) { it.url }
            if (aliases.values.any { urls -> urls.any { it in incoming } }) {
                ledger.formerLinks(type, listing.owner, rows)
            } else {
                emptyMap()
            }
        } else {
            emptyMap()
        }
        val parked = if (rows.any { it.since != null }) {
            ledger.placeholders(type, listOf(listing.owner))
        } else {
            emptySet()
        }
        val plan = listing.match(
            rows.filterNot { it.id in parked }.map {
                RemoteEvidence(
                    it.id, it.url, it.name, it.originalNumber ?: it.savedSourceNumber ?: it.number,
                    it.groups, it.correction != null, it.since,
                    aliases[it.id].orEmpty(), it.confirmed != null,
                    ChapterMatch(it.exactNumber, it.volume, it.language),
                    former[it.id],
                )
            },
        )
        val resolved = if (listing.conflicts.isNotEmpty() ||
            (
                listing.complete && plan.blocked.isNotEmpty() &&
                    rows.any { it.disputedName != null || it.confirmed != null }
                )
        ) {
            resolveDisputes(listing, plan, rows, parked, aliases)
        } else {
            plan
        }
        val guarded = guardMoves(listing, resolved, rows, aliases, former)
        if (aliases.isEmpty() || !listing.complete || guarded.blocked.isEmpty()) return guarded
        // A former URL reserves the right to move progress, not the URL itself. The source
        // can reuse it for another volume even while the original is still available.
        val owners = aliases.flatMap { (id, urls) -> urls.map { it to id } }.groupBy({ it.first }, { it.second })
        val occupied = rows.mapTo(hashSetOf()) { it.url }
        val held = guarded.retain.mapTo(hashSetOf()) { it.id }
        val byId = rows.associateBy { it.id }
        val offered = mutableMapOf<String, Long>()
        val marked = hidden(type)
        for (candidate in listing.arrivals) {
            val url = candidate.url
            if (url !in guarded.blocked || url in occupied || url in listing.disputed) continue
            val id = owners[url]?.singleOrNull() ?: continue
            val row = byId[id] ?: continue
            if (row.pending != 0L || row.translated != 0L ||
                marked(row.source, url) || marked(row.source, row.url)
            ) {
                continue
            }
            offered[url] = id
        }
        return if (offered.isEmpty()) {
            guarded
        } else {
            guarded.copy(
                blocked = guarded.blocked - offered.keys,
                review = guarded.review + offered.values.filter { it in held },
                keepUnread = guarded.keepUnread + offered.filterValues { it in held }.keys,
                fresh = guarded.fresh + offered.filterValues { it !in held }.keys,
            )
        }
    }

    private fun resolveDisputes(
        listing: RemoteListing,
        plan: RemoteRefreshPlan,
        rows: List<ReleaseRow>,
        parked: Set<Long>,
        aliases: Map<Long, Set<String>>,
    ): RemoteRefreshPlan {
        val byUrl = rows.filterNot { it.id in parked }.groupBy { it.url }
        val hidden = hidden(listing.type)
        val replacements = mutableSetOf<String>()
        val moves = plan.moves.toMutableList()
        // A contested address can go offline between two complete listings. The retained
        // release still needs its own local receipt. A backup timestamp or Undo never suffices.
        // A still-listed owner cannot also be returning at an earlier address. This
        // lets a later occupant return to its own address after a confirmed absence.
        val missing = listing.missing.mapTo(hashSetOf()) { it.id }
        val reserved = rows.asSequence().filter { it.since != null || it.id in missing || it.pending != 0L }
            .flatMap { aliases[it.id].orEmpty() }.toHashSet()
        for (candidate in listing.arrivals) {
            val url = candidate.url
            if (url !in plan.blocked || url in reserved || url in listing.disputed) continue
            val claims = byUrl[url] ?: continue
            if (claims.any { it.since == null || it.pending != 0L }) continue
            val matching = claims.filter { it.matchesListing(candidate) }
            if (matching.isEmpty()) {
                // A missing listing between two editions must not change the outcome.
                // Insert the new edition unread and keep all activity on the old one.
                if (claims.none { it.translated != 0L || it.edited || hidden(it.source, url) }) {
                    replacements += url
                }
                continue
            }
            val returning = matching.singleOrNull() ?: continue
            if ((returning.disputedName == null && returning.confirmed == null) ||
                claims.any { it.id != returning.id && it.confirmed == null && it.disputedName == null }
            ) {
                continue
            }
            moves += RemoteMove(returning.id, url, url, candidate.order, candidate.page)
        }
        for ((url, candidate) in listing.conflicts) {
            val claims = byUrl[url] ?: continue
            val current = claims.singleOrNull { it.since == null } ?: continue
            if (current.pending != 0L || current.translated != 0L || current.edited ||
                hidden(current.source, url)
            ) {
                continue
            }
            if (url in reserved) continue
            val matching = claims.filter { it.since != null && it.matchesListing(candidate) }
            val returning = matching.singleOrNull()
            if (matching.isEmpty()) {
                replacements += url
            } else if (returning != null && (returning.disputedName != null || returning.confirmed != null) &&
                returning.pending == 0L && returning.translated == 0L
            ) {
                moves += RemoteMove(returning.id, url, url, candidate.order, candidate.page)
            }
        }
        return plan.copy(
            moves = moves,
            replacements = replacements,
            keepUnread = plan.keepUnread + replacements.intersect(listing.disputed),
            fresh = replacements - listing.disputed,
        )
    }

    private fun ReleaseRow.matchesListing(candidate: ReleaseCandidate) =
        name == candidate.name && number == candidate.number && groups == candidate.groups

    private fun guardMoves(
        listing: RemoteListing,
        plan: RemoteRefreshPlan,
        rows: List<ReleaseRow>,
        aliases: Map<Long, Set<String>>,
        former: Map<Long, String>,
    ): RemoteRefreshPlan {
        val type = listing.type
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
            it.from != it.to && (
                review || row.translated != 0L ||
                    (it.to in aliases[row.id].orEmpty() && it.to != former[row.id])
                )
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
            downloads.withOwnerFiles(listing.type, listing.owner) {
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
                        val download = checkNotNull(folder).locate(row, returningAt = move.to)
                        if (download == null) {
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
                        listing.conflicts[item.url]?.let { candidate ->
                            ledger.recordDispute(id, row, at, candidate.name, candidate.number)
                        }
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
                            transfers.claims(id).forEach { claim ->
                                // The user may have changed storage while we inspected the other rows.
                                val _ = downloads.files(type, checkNotNull(folder).rootId)
                                transfers.release(claim)
                            }
                        }
                    }
                    write()
                }
                // The addresses are committed. Leaving the screen cannot abandon the remaining
                // files under their old names. Provider failures still leave a retryable journal.
                if (pending.isNotEmpty()) {
                    withContext(NonCancellable) {
                        var moved = false
                        try {
                            for (id in pending) {
                                val attempt = runCatchingCancellable {
                                    downloads.transfer(type, owner, id, fresh = true)
                                }
                                if (attempt.isSuccess) moved = true
                            }
                        } finally {
                            if (moved) downloads.reindex(type)
                        }
                    }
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
