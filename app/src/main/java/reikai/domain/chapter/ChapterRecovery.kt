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

    internal suspend fun reordered(type: StoredType, owner: Long) = ledger.groupedRecords(type, owner).isNotEmpty()

    internal suspend fun reversesLabel(type: StoredType, owner: Long, id: Long, next: String): Boolean {
        val row = ledger.rows(type, owner).singleOrNull { it.id == id } ?: return false
        return ledger.reversesLabel(row, next)
    }

    internal suspend fun returning(type: StoredType, owner: Long, changes: Map<String, ReleaseCandidate>): Set<String> {
        if (!ledger.retained(type, owner)) return emptySet()
        return ledger.rows(type, owner).mapNotNullTo(hashSetOf()) { row ->
            val next = changes[row.url]
            row.url.takeIf { next != null && row.since != null && row.matchesListing(next) }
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
                    read = it.read && !it.edited && it.pending == 0L,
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
        val resumed = if (resolved.moves.isEmpty()) resume(listing, rows, aliases) else emptyList()
        val combined = if (resumed.isEmpty()) resolved else resolved.copy(moves = resumed)
        val guarded = guardMoves(listing, combined, rows, aliases, former)
        // An alias reserves the right to move progress, never the right to suppress a live URL.
        if (!listing.complete || guarded.blocked.isEmpty()) return guarded
        val occupied = rows.filter { it.since == null }.mapTo(hashSetOf()) { it.url }
        val reserved = combined.moves.filter { it.position }.mapTo(hashSetOf()) { it.to }
        val offered = listing.arrivals.mapNotNull {
            it.url.takeIf { url -> url in guarded.blocked && url !in occupied && url !in reserved }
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
            if (matching.isEmpty()) {
                // A missing listing between two editions must not change the outcome.
                // Insert the new edition unread and keep all activity on the old one.
                replacements += url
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
            if (current.pending != 0L) continue
            val matching = claims.filter { it.since != null && it.matchesListing(candidate) }
            val returning = matching.singleOrNull()
            if (matching.isEmpty()) {
                replacements += url
            } else if (returning != null && (returning.disputedName != null || returning.confirmed != null) &&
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
    private suspend fun stamp(
        listing: RemoteListing,
        rows: List<ReleaseRow>,
        moves: List<RemoteMove>,
        at: Long,
    ): String? {
        if (moves.isEmpty()) return null
        val byId = rows.associateBy { it.id }
        val live = rows.filter { it.since == null }.associateBy { it.url }
        val versions = ledger.editVersions(listing.type, listing.owner)
        val evidence = buildString {
            for (move in moves.sortedBy { it.id }) {
                val old = byId.getValue(move.id)
                val target = live[move.to] ?: return null
                if (old.since != at || target.protected || target.moves != 0L) return null
                for (row in listOf(old, target)) {
                    appendLine(row.copy(title = ""))
                    appendLine(versions[row.id].orEmpty().sorted())
                }
            }
        }
        return "$at:${Hash.sha256(evidence)}"
    }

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
        val holds = options.heldMoves(listing.type, listing.owner).get()
        if (holds.isEmpty()) return emptyList()
        val reserved = aliases.values.flatten().toSet()
        val active = rows.filter { it.since == null }.associateBy { it.url }
        val result = mutableListOf<RemoteMove>()
        for (hold in holds) {
            val at = hold.substringBefore(':').toLongOrNull() ?: continue
            val prior = rows.filter { it.since == at && it.confirmed == null && it.disputedName == null }
            if (prior.isEmpty()) continue
            // Re-run the ordinary matching rules against the complete current source list.
            val replay = listing.copy(
                missing = prior.map { SyncedChapter(it.id, it.url) },
                arrivals = listing.surviving.values + listing.arrivals,
                surviving = emptyMap(),
            )
            val moves = replay.match(
                prior.map {
                    RemoteEvidence(
                        it.id, it.url, it.name, it.savedSourceNumber ?: it.number, it.groups,
                        it.correction != null, null, aliases[it.id].orEmpty(),
                        match = ChapterMatch(it.exactNumber, it.volume, it.language),
                    )
                },
            ).moves
            if (moves.any { move ->
                    val target = active[move.to]
                    val incoming = listing.surviving[move.to]
                    target == null || incoming == null || !target.matchesListing(incoming) || move.to in reserved
                }
            ) {
                continue
            }
            if (stamp(listing, rows, moves, at) != hold) continue
            result += moves.map { it.copy(shadow = active.getValue(it.to).id) }
        }
        return result
    }

    // Each link has at most one arrival and one departure. Walk open chains from
    // their starts first. Any move left over belongs to a cycle.
    private fun moveGroups(shifts: List<RemoteMove>): List<List<RemoteMove>> {
        val remaining = shifts.associateByTo(mutableMapOf()) { it.from }
        val arrivals = shifts.mapTo(hashSetOf()) { it.to }
        val starts = shifts.filter { it.from !in arrivals }
        return buildList {
            for (start in starts + shifts) {
                val first = remaining.remove(start.from) ?: continue
                add(generateSequence(first) { remaining.remove(it.to) }.toList())
            }
        }
    }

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
        val positions = plan.moves.filter { it.position }
        if (positions.isNotEmpty()) {
            val active = rows.filter { it.since == null }.associateBy { it.url }
            fun busy(url: String): Boolean {
                val row = active[url] ?: return false
                return row.pending != 0L || hidden(row.source, url) || !downloads.ready(type, row.id)
            }
            fun blocked(move: RemoteMove) = review || busy(move.from) || busy(move.to) ||
                hidden(listing.source, move.to) || move.to in aliases[move.id].orEmpty()
            val hold = moveGroups(positions).filter { it.any(::blocked) }.flatten()
                .flatMapTo(hashSetOf()) { listOf(it.from, it.to) }
            if (hold.isNotEmpty()) {
                val available = plan.copy(
                    moves = plan.moves.filterNot { it.from in hold },
                    retain = plan.retain.filterNot { it.url in hold },
                    blocked = plan.blocked + hold,
                    replacements = plan.replacements - hold,
                    fresh = plan.fresh - hold,
                )
                return guardMoves(listing, available, rows, aliases, former)
            }
        }
        val (deferred, candidates) = plan.moves.partition {
            val row = byId.getValue(it.id)
            val marked = hidden(row.source, it.from) || hidden(row.source, it.to)
            row.pending != 0L || (it.from != it.to && marked)
        }
        val (blocked, allowed) = candidates.partition {
            val row = byId.getValue(it.id)
            it.from != it.to && (
                review ||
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
                val incoming = listing.arrivals.associateBy { it.url }
                val aliases = ledger.aliases(type, owner)
                val shifts = plan.moves.filter { it.position }
                val destinations = shifts.mapTo(hashSetOf()) { it.to }
                val departures = plan.retain.filter { it.url in destinations }.associateBy { it.url }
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
                val located = mutableMapOf<Long, VerifiedDownload>()
                for (move in plan.moves) {
                    val row = rows.getValue(move.id)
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
                    } else if (move.position) {
                        // The plan was ready before the scan. A late file conflict invalidates the whole shift.
                        throw ChapterRefreshDeferred()
                    } else if (move.shadow == null && (row.since != null || !move.sameAddress(listing))) {
                        skipped += move
                    }
                }
                // A blocked review target already exists. Leave it for manual review without
                // inserting a duplicate or preventing unrelated new chapters from arriving.
                val unread = skipped.mapTo(hashSetOf()) { it.to }
                val at = System.currentTimeMillis()
                val batch = UUID.randomUUID().toString()
                val tokens = mutableMapOf<Long, String>()
                for (group in moveGroups(shifts)) {
                    // Even a lone positional move needs its saved slot for Undo.
                    val token = "moves:${group.size}:$batch:${group.first().id}"
                    for (move in group) tokens[move.id] = token
                }
                val pending = mutableListOf<Long>()
                var held: String? = null
                val result = ledger.atomic {
                    if (ledger.rows(type, owner) != before ||
                        resolve(listing, before) != plan
                    ) {
                        throw ChapterRefreshDeferred()
                    }
                    val slots = if (shifts.isEmpty()) emptyMap() else ledger.slots(type, owner)
                    // A replacement can arrive weeks after retention. The old release still
                    // owns its saved decisions even when the link now points elsewhere.
                    val reused = plan.replacements + unread
                    for (row in before) {
                        if (row.since == null) {
                            listing.changes[row.url]?.let { ledger.rememberLabel(type, row, it.name, at) }
                        } else if (row.url in reused) {
                            ledger.detachMarks(type, row)
                        }
                    }
                    for (item in plan.retain) {
                        val row = rows.getValue(item.id)
                        // Do not strand an offline copy if a storage provider is down. A conflicting
                        // live address must still be isolated so it cannot serve different content.
                        val evidence = saved.getValue(row.id)
                        if (item.url in destinations) {
                            if (evidence.isFailure || !downloads.ready(type, row.id)) throw ChapterRefreshDeferred()
                            val id = ledger.retain(type, row, at, confirm = false)
                            ledger.detachMarks(type, row)
                            evidence.getOrNull()?.let { transfers.protect(id, it.root, it.path, it.proof) }
                            continue
                        }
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
                    // Keep only the latest positional shift for each participant. Never truncate
                    // a manual move or an ordinary repair needed to recognize old backups.
                    if (shifts.isNotEmpty()) {
                        val active = shifts.map { rows.getValue(it.id) }
                        val current = active.associateBy { it.recovery }
                        for (record in ledger.groupedRecords(type, owner)) {
                            if (current[record.recovery_id]?.moves == record.sequence) {
                                ledger.forget(record.recovery_id, record.sequence)
                            }
                        }
                        ledger.stage(type, active, at)
                    }
                    suspend fun applyMoves(positions: Boolean) {
                        val staged = if (!positions) emptyMap() else ledger.rows(type, owner).associateBy { it.id }
                        val inserted = staged.values.filter {
                            it.since == null && it.id !in rows
                        }.associateBy { it.url }
                        for ((move, file) in moves) {
                            if (move.position != positions) continue
                            val row = if (move.position) staged.getValue(move.id) else rows.getValue(move.id)
                            check(downloads.ready(type, row.id))
                            val shadow = move.shadow?.let(rows::getValue)
                            if (shadow != null) check(downloads.ready(type, shadow.id))
                            val id = ledger.link(
                                type, row, move.to, shadow, tokens[move.id] ?: batch, at,
                                row.url in aliases[row.id].orEmpty(),
                                marks.parked(
                                    type,
                                    row,
                                ),
                                file, move.order, move.page,
                                incoming[move.to]?.takeIf { file == null }?.name,
                                if (move.position) {
                                    slots.getValue(move.id).copy(
                                        inserted = inserted[move.from]?.id,
                                        removed = departures[move.to]?.id,
                                        removedAt = at.takeIf { move.to in departures },
                                    )
                                } else {
                                    null
                                },
                                if (move.position) incoming.getValue(move.to).number else null,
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
                    }
                    applyMoves(positions = false)
                    // Capture the actual inserted IDs. Undo must not park an unrelated occupant.
                    write(unread).also {
                        if (shifts.isNotEmpty()) applyMoves(positions = true)
                        if (plan.held.isNotEmpty()) {
                            ledger.ensureKeys(type, owner)
                            held = stamp(listing, ledger.rows(type, owner), plan.held, at)
                        }
                    }
                }
                val resumed = moves.keys.filter { it.shadow != null }.mapTo(hashSetOf()) { rows.getValue(it.id).since }
                if (held != null || resumed.isNotEmpty()) {
                    val markers = options.heldMoves(type, owner)
                    val next = markers.get().filterNotTo(mutableSetOf()) {
                        it.substringBefore(':').toLongOrNull() in
                            resumed
                    }
                    held?.let { next.add(it) }
                    if (next.isEmpty()) markers.delete() else markers.set(next)
                }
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
