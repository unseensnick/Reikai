package reikai.domain.chapter

import dev.zacsweers.metro.Inject
import eu.kanade.tachiyomi.util.lang.Hash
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

    internal suspend fun reconcileHidden(type: StoredType, before: List<ReleaseRow>) {
        if (before.isNotEmpty()) marks.reconcile(type, before) { ledger.rows(type, before.first().owner) }
    }

    internal fun parkedHidden(type: StoredType, row: ReleaseRow) = marks.parked(type, row)

    suspend fun pending(type: StoredType, owner: Long) = ledger.pending()
        .filter { it.first == type && it.second == owner }.mapTo(hashSetOf()) { it.third }

    // Undo and empty targets can leave a retained row without evidence of a source return.
    private val ReleaseRow.hasReturnEvidence get() = disputedName != null || confirmed != null

    internal suspend fun returning(type: StoredType, owner: Long, changes: Map<String, ReleaseCandidate>): Set<String> {
        if (!ledger.retained(type, owner)) return emptySet()
        return ledger.rows(type, owner).mapNotNullTo(hashSetOf()) { row ->
            val next = changes[row.url]
            row.url.takeIf { next != null && row.since != null && row.hasReturnEvidence && row.matchesListing(next) }
        }
    }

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
        val returning = aliases.isNotEmpty() && listing.complete && listing.arrivals.isNotEmpty() && run {
            val incoming = listing.arrivals.mapTo(hashSetOf()) { it.url }
            aliases.values.any { urls -> urls.any { it in incoming } }
        }
        val former = if (returning) ledger.formerLinks(type, listing.owner, rows) else emptyMap()
        val previous = if (returning) ledger.returnLinks(type, listing.owner, rows) else emptyMap()
        val parked = if (rows.any { it.since != null }) {
            ledger.placeholders(type, listOf(listing.owner))
        } else {
            emptySet()
        }
        val plan = listing.match(
            rows.filterNot { it.id in parked }.map {
                RemoteEvidence(
                    it.id, it.url, it.name, it.originalNumber ?: it.savedSourceNumber ?: it.number,
                    it.groups, it.since,
                    aliases[it.id].orEmpty(), it.confirmed != null,
                    ChapterMatch(it.exactNumber, it.volume, it.language),
                    former[it.id],
                    read = it.read && !it.edited && it.pending == 0L,
                    previous = previous[it.id].orEmpty(),
                )
            },
        )
        val resolved = if (listing.conflicts.isNotEmpty() ||
            (
                listing.complete && plan.blocked.isNotEmpty() &&
                    rows.any { it.hasReturnEvidence }
                )
        ) {
            resolveDisputes(listing, plan, rows, parked, aliases)
        } else {
            plan
        }
        val resumed = if (resolved.moves.isEmpty()) resume(listing, rows, aliases) else emptyList()
        val combined = if (resumed.isEmpty()) resolved else resolved.copy(moves = resumed)
        val guarded = guardMoves(listing, combined, rows, aliases, former, previous)
        // An alias reserves the right to move progress, never the right to suppress a live URL.
        if (guarded.blocked.isEmpty()) return guarded
        val occupied = rows.filter { it.since == null }.mapTo(hashSetOf()) { it.url }
        val offered = listing.arrivals.mapNotNull {
            it.url.takeIf { url -> url in guarded.blocked && url !in occupied }
        }.toSet()
        val held = guarded.retain.mapTo(hashSetOf()) { it.id }
        val fresh = rows.asSequence().filter { it.since == null && it.id !in held }
            .flatMap { aliases[it.id].orEmpty() }.filter { it in offered }.toSet()
        return guarded.copy(
            blocked = guarded.blocked - offered,
            keepUnread = guarded.keepUnread + offered,
            fresh = guarded.fresh + fresh,
            replacements = guarded.replacements + (offered - guarded.moves.mapTo(hashSetOf()) { it.to }),
        )
    }

    private fun resolveDisputes(
        listing: RemoteListing,
        plan: RemoteRefreshPlan,
        rows: List<ReleaseRow>,
        parked: Set<Long>,
        aliases: Map<Long, Set<String>>,
    ): RemoteRefreshPlan {
        val byUrl = rows.filterNot { it.id in parked }.groupBy { it.url }
        val replacements = plan.replacements.toMutableSet()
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
                .ifEmpty { claims.filter { candidate.isStill(it.name, it.groups) } }
            if (matching.isEmpty()) {
                // A missing listing between two editions must not change the outcome.
                // Insert the new edition unread and keep all activity on the old one.
                replacements += url
                continue
            }
            val returning = matching.singleOrNull() ?: continue
            if (!returning.hasReturnEvidence ||
                claims.any { it.id != returning.id && !it.hasReturnEvidence }
            ) {
                continue
            }
            moves += RemoteMove(returning.id, url, url, candidate.order, candidate.page)
        }
        for ((url, candidate) in listing.conflicts) {
            val claims = byUrl[url] ?: continue
            val current = claims.singleOrNull { it.since == null } ?: continue
            if (current.pending != 0L) continue
            val matching = claims.filter { it.since != null && it.matchesListing(candidate) }
            val returning = matching.singleOrNull()
            if (matching.isEmpty()) {
                replacements += url
            } else if (returning != null && returning.hasReturnEvidence &&
                returning.pending == 0L
            ) {
                moves += RemoteMove(returning.id, url, url, candidate.order, candidate.page)
            } else {
                replacements += url
            }
        }
        return plan.copy(
            moves = moves,
            replacements = replacements,
            keepUnread = plan.keepUnread + replacements.intersect(listing.disputed),
            fresh = plan.fresh + replacements,
        )
    }

    private fun ReleaseRow.matchesListing(candidate: ReleaseCandidate) =
        candidate.confirms(name, savedSourceNumber ?: number, groups)

    // A digest identifies one batch without keeping a second list of private URLs. The
    // timestamp alone is never evidence of a hold. Undo and failed file checks use it too.

    /**
     * The waiting chapters whose stand-in is still listed as the same chapter, each judged alone. The pair was matched
     * when the link changed, so only what happened since can stop it. A link joins both readings, so reading the
     * stand-in meanwhile is no obstacle; what the reader decided on it by hand is, and waits for review.
     */
    private suspend fun resume(
        listing: RemoteListing,
        rows: List<ReleaseRow>,
        aliases: Map<Long, Set<String>>,
    ): List<RemoteMove> {
        if (!listing.complete || listing.surviving.isEmpty() || listing.missing.isNotEmpty() ||
            listing.changes.isNotEmpty() || options.reviewMoves()
        ) {
            return emptyList()
        }
        val holds = options.held(listing.type, listing.owner)
        if (holds.isEmpty()) return emptyList()
        val byId = rows.associateBy { it.id }
        val reserved = aliases.values.flatten().toSet()
        val decided = ledger.decided(listing.type, listing.owner)
        return holds.mapNotNull { hold ->
            val row = byId[hold.id]?.takeIf {
                it.since == hold.at && it.moves == hold.moves && it.pending == 0L && !it.hasReturnEvidence
            }
            val standIn = byId[hold.standIn]?.takeIf {
                it.since == null && it.pending == 0L && !it.edited && it.translated == 0L &&
                    it.id !in decided && it.url !in reserved
            }
            val listed = standIn?.let { listing.surviving[it.url] }
            if (row == null || listed == null || !standIn.matchesListing(listed) ||
                !listed.isStill(row.name, row.groups)
            ) {
                null
            } else {
                RemoteMove(row.id, row.url, standIn.url, listed.order, listed.page, shadow = standIn.id)
            }
        }
    }

    private fun guardMoves(
        listing: RemoteListing,
        plan: RemoteRefreshPlan,
        rows: List<ReleaseRow>,
        aliases: Map<Long, Set<String>>,
        former: Map<Long, String>,
        previous: Map<Long, Set<String>>,
    ): RemoteRefreshPlan {
        val type = listing.type
        if (plan.moves.isEmpty() && rows.none { it.pending != 0L }) return plan
        val byId = rows.associateBy { it.id }
        val review = plan.moves.count { it.from != it.to } > 1 && options.reviewMoves()
        val hidden = hidden(type)
        // An existing hide at the destination may belong to another release.
        val (deferred, candidates) = plan.moves.partition {
            val row = byId.getValue(it.id)
            row.pending != 0L || (it.from != it.to && hidden(row.source, it.to))
        }
        val (blocked, allowed) = candidates.partition {
            val reserved = it.to in aliases[it.id].orEmpty() && it.to != former[it.id] &&
                it.to !in previous[it.id].orEmpty()
            it.from != it.to && (review || reserved)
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
            held = if (review) waiting.filter { it.to !in aliases[it.id].orEmpty() } else emptyList(),
            keepUnread = plan.keepUnread + blocked.map { it.to },
        )
    }

    suspend fun <T> commit(listing: RemoteListing, plan: RemoteRefreshPlan, write: suspend (Set<String>) -> T): T {
        if (plan.moves.isEmpty() && plan.retain.isEmpty() && plan.replacements.isEmpty() && listing.changes.isEmpty()) {
            return write(emptySet())
        }
        return withIOContext {
            downloads.awaitReady(listing.type)
            downloads.withOwnerFiles(listing.type, listing.owner) {
                val type = listing.type
                val owner = listing.owner
                val before = ledger.rows(type, owner)
                if (resolve(listing, before) != plan) throw ChapterRefreshDeferred()
                val rows = before.associateBy { it.id }
                val hidden = hidden(type)
                val incoming = listing.arrivals.associateBy { it.url }
                val aliases = ledger.aliases(type, owner)
                // Only a partial write matching this release (or its destination) makes its file ambiguous.
                val folder = runCatchingCancellable { downloads.scan(type, owner) }.getOrNull()
                val saved = plan.retain.associate { item ->
                    val row = rows.getValue(item.id)
                    row.id to runCatchingCancellable {
                        check(downloads.ready(type, row.id))
                        checkNotNull(folder).locate(row, leaving = true)
                    }
                }
                val moves = mutableMapOf<RemoteMove, FileBinding?>()
                val skipped = mutableListOf<RemoteMove>()
                val located = mutableMapOf<Long, VerifiedDownload>()
                for (move in plan.moves) {
                    val row = rows.getValue(move.id)
                    if (row.since != null && move.from == move.to && folder?.readable != true) {
                        // Back at its own link while storage is unreadable. Without a saved file it needs none;
                        // with one it waits, and the next refresh finds it arriving again.
                        if (row.recovery?.let { transfers.claims(it) }.isNullOrEmpty()) moves[move] = null
                        continue
                    }
                    val result = runCatchingCancellable {
                        check(downloads.ready(type, row.id))
                        val download = checkNotNull(folder).locate(row, returningAt = move.to)
                        move.shadow?.let { id ->
                            check(downloads.ready(type, id))
                            folder.ensureEmpty(rows.getValue(id), download)
                        }
                        if (download == null) {
                            null
                        } else {
                            located[row.id] = download
                            folder.destination(row, move.to, download, move.shadow)
                        }
                    }
                    if (result.isSuccess) {
                        moves[move] = result.getOrNull()
                    } else if (move.shadow == null && (row.since != null || !move.sameAddress(listing))) {
                        skipped += move
                    }
                }
                // A blocked review target already exists. Leave it for manual review without
                // inserting a duplicate or preventing unrelated new chapters from arriving.
                val unread = skipped.mapTo(hashSetOf()) { it.to }
                val at = System.currentTimeMillis()
                val batch = UUID.randomUUID().toString()
                val pending = mutableListOf<Long>()
                var held = emptyList<HeldMove>()
                val targets = plan.moves.mapNotNullTo(hashSetOf()) { it.shadow }
                val result = ledger.atomic {
                    // Checking the downloads takes long enough to read on meanwhile, which changes no release
                    val now = ledger.rows(type, owner)
                    fun List<ReleaseRow>.releases() = map { if (it.id in targets) it else it.apartFromReading() }
                    if (now.releases() != before.releases() || resolve(listing, now) != plan) {
                        throw ChapterRefreshDeferred()
                    }
                    val rows = now.associateBy { it.id }
                    // A replacement can arrive weeks after retention. The old release still
                    // owns its saved decisions even when the link now points elsewhere.
                    val reused = plan.replacements + unread
                    for (row in now) {
                        if (row.since == null) {
                            listing.changes[row.url]?.let {
                                ledger.rememberLabel(type, row, it.name, at)
                                ledger.forgetLabelFacts(type, row)
                            }
                        } else if (row.url in reused) {
                            ledger.detachMarks(type, row)
                        }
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
                            ledger.detachMarks(type, row)
                        }
                        evidence.getOrNull()?.let { transfers.protect(id, it.root, it.path, it.proof) }
                    }
                    // A failed file check cannot make the source listing disappear. Preserve
                    // the old edition without expiry and insert a separate unread row below.
                    for (move in skipped) {
                        val row = rows.getValue(move.id)
                        if (row.since == null) {
                            val id = ledger.retain(type, row, at, confirm = false)
                            located[row.id]?.let { transfers.protect(id, it.root, it.path, it.proof) }
                        }
                    }
                    for ((move, file) in moves) {
                        val row = rows.getValue(move.id)
                        check(downloads.ready(type, row.id))
                        val shadow = move.shadow?.let(rows::getValue)
                        if (shadow != null) check(downloads.ready(type, shadow.id))
                        // A saved file is found by its title. The next refresh renames both together.
                        val label = incoming[move.to]?.takeIf { file == null && row.id !in located }
                        val id = ledger.link(
                            type, row, move.to, shadow, batch, at,
                            row.url in aliases[row.id].orEmpty(),
                            marks.parked(
                                type,
                                row,
                            ) || hidden(row.source, row.url),
                            file, move.order, move.page,
                            label?.name, label?.number, label?.rawNumber,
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
                    write(unread).also {
                        val retry = skipped.filter { it.from != it.to && rows.getValue(it.id).since == null }
                        val waiting = plan.held + retry
                        if (waiting.isNotEmpty()) {
                            val after = ledger.rows(type, owner)
                            val live = after.filter { it.since == null }.associateBy { it.url }
                            val kept = after.filter { it.since == at }.associateBy { it.id }
                            held = waiting.mapNotNull { move ->
                                val row = kept[move.id] ?: return@mapNotNull null
                                live[move.to]?.let { HeldMove(at, row.id, row.moves, it.id) }
                            }
                        }
                    }
                }
                options.hold(type, owner, settled = moves.keys.mapTo(hashSetOf()) { it.id }, waiting = held)
                reconcileHidden(type, before)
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
                    listing.disputed.size + skipped.size + plan.review.size + listing.changes.size,
                    moves.size,
                )
                result
            }
        }
    }
}
