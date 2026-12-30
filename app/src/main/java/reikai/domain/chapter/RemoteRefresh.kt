package reikai.domain.chapter

import reikai.domain.library.StoredType

data class RemoteEvidence(
    val id: Long,
    val url: String,
    val name: String,
    val number: Double,
    val groups: List<String>,
    val corrected: Boolean,
    val unavailableAt: Long?,
    val aliases: Set<String>,
    val confirmed: Boolean = false,
    val match: ChapterMatch = ChapterMatch.Empty,
    val former: String? = null,
    val read: Boolean = false,
)

data class ReleaseCandidate(
    val url: String,
    val name: String,
    val number: Double,
    val groups: List<String>,
    val order: Long? = null,
    val page: String? = null,
    val match: ChapterMatch = ChapterMatch.Empty,
) {
    fun position() = ChapterPosition(url, name, number, groups, match)
}

data class RemoteListing(
    val type: StoredType,
    val owner: Long,
    val source: String,
    val titleUrl: String,
    val complete: Boolean,
    val missing: List<SyncedChapter>,
    val arrivals: List<ReleaseCandidate>,
    val disputed: Set<String> = emptySet(),
    val conflicts: Map<String, ReleaseCandidate> = emptyMap(),
    val changes: Map<String, ReleaseCandidate> = emptyMap(),
    val surviving: Map<String, ReleaseCandidate> = emptyMap(),
    val pairing: ChapterPairing? = null,
) {
    internal val origin = absoluteAddress(titleUrl)?.first

    // Each listing belongs to one refresh. Recheck the complete evidence after file inspection
    // and again inside the transaction. Only the pure label and address comparison can be reused.
    private var compared: Pair<List<RemoteEvidence>, RemoteRefreshPlan>? = null

    internal fun match(rows: List<RemoteEvidence>): RemoteRefreshPlan {
        compared?.let { if (it.first == rows) return it.second }
        return planRemoteRefresh(this, rows).also { compared = rows to it }
    }
}

data class RemoteMove(
    val id: Long,
    val from: String,
    val to: String,
    val order: Long? = null,
    val page: String? = null,
    val shadow: Long? = null,
    val position: Boolean = false,
)

data class RemoteRefreshPlan(
    val retain: List<SyncedChapter>,
    val moves: List<RemoteMove>,
    val blocked: Set<String>,
    val keepUnread: Set<String> = emptySet(),
    val review: Set<Long> = emptySet(),
    val replacements: Set<String> = emptySet(),
    val fresh: Set<String> = emptySet(),
    val held: List<RemoteMove> = emptyList(),
    val readOnly: Set<String> = emptySet(),
)

/** Match equivalent addresses first. A changed link requires independent evidence from
 * both complete lists. A previous address alone can only prevent a move. */
fun planRemoteRefresh(listing: RemoteListing, known: List<RemoteEvidence>): RemoteRefreshPlan {
    if (!listing.complete && (listing.missing.isNotEmpty() || listing.disputed.isNotEmpty())) {
        throw ChapterRefreshDeferred()
    }
    val missing = listing.missing.associate { it.id to it.url }
    val rows = known.associateBy { it.id }
    if (missing.size != listing.missing.size || rows.size != known.size ||
        listing.missing.any { rows[it.id]?.url != it.url || rows[it.id]?.unavailableAt != null }
    ) {
        throw ChapterRefreshDeferred()
    }
    if (listing.arrivals.isEmpty()) return RemoteRefreshPlan(listing.missing, emptyList(), listing.disputed)

    val origin = listing.origin
    val claims = mutableMapOf<String, RemoteEvidence?>()
    val destinations = listing.arrivals.groupBy { addressKey(it.url, origin) }
    for (row in known) {
        val key = addressKey(row.url, origin)
        if (claims.containsKey(key)) claims[key] = null else claims[key] = row
        for (alias in row.aliases) {
            // A previous repair can leave this same URL with another spelling. Only a different
            // address needs a separate reservation against being reused by an unrelated release.
            val reserved = addressKey(alias, origin)
            if (reserved == key) continue
            // Only a recorded move on this device can vouch for this former address. If
            // the current address is also listed, it has priority over any earlier spelling.
            claims[reserved] = row.takeIf {
                alias == row.former && key !in destinations && reserved !in claims &&
                    destinations[reserved]?.singleOrNull()?.url == alias
            }
        }
    }

    val blocked = listing.disputed.toMutableSet()
    val moves = mutableMapOf<Long, RemoteMove>()
    val readOnly = mutableSetOf<String>()
    val live = known.filter { it.unavailableAt == null }
    val byUrl = live.associateBy { it.url }
    val arrivals = listing.arrivals.associateBy { it.url }
    val pairing = listing.pairing ?: run {
        val old = live.map { ChapterPosition(it.url, it.name, it.number, it.groups, it.match) }
        val kept = old.filter { byUrl.getValue(it.url).id !in missing }
            .map { listing.surviving[it.url]?.position() ?: it }
        val next = kept + listing.arrivals.map { it.position() }
        matchChapters(old, next, listing.complete, titleUrl = listing.titleUrl)
    }
    val replacements = mutableSetOf<String>()
    val positions = mutableSetOf<String>()
    for ((a, b) in pairing.pairs) {
        val prior = byUrl[a.url] ?: continue
        val next = arrivals[b.url] ?: continue
        if (a.url == b.url || prior.id !in missing || a.url in listing.disputed || b.url in listing.disputed) continue
        val key = addressKey(b.url, origin)
        val occupied = b.url in byUrl || a.url in arrivals
        if (destinations[key]?.size != 1 || (!occupied && key in claims)) continue
        if (occupied) {
            positions += b.url
            if (a.url in arrivals) positions += a.url
        }
        moves[prior.id] = RemoteMove(prior.id, a.url, b.url, next.order, next.page, position = occupied)
    }
    val targets = moves.values.mapTo(hashSetOf()) { it.to }
    replacements += positions - targets
    for ((key, candidates) in destinations) {
        if (key !in claims || candidates.all { it.url in positions }) continue
        val candidate = candidates.singleOrNull()
        val prior = claims[key]
        if (candidate == null || prior == null || !listing.complete || prior.id in moves ||
            prior.url in listing.disputed || candidate.url in listing.disputed ||
            !prior.canMoveTo(candidate, missing)
        ) {
            candidates.mapTo(blocked) { it.url }
            continue
        }
        moves[prior.id] = RemoteMove(prior.id, prior.url, candidate.url, candidate.order, candidate.page)
    }
    for ((next, sources) in pairing.copies) {
        if (next.url !in positions && next.url !in blocked && addressKey(next.url, origin) !in claims &&
            sources.all { byUrl[it.url]?.read == true && it.url !in listing.disputed }
        ) {
            readOnly += next.url
        }
    }
    return RemoteRefreshPlan(
        listing.missing.filterNot { it.id in moves },
        moves.values.toList(),
        blocked,
        pairing.uncertain - positions,
        replacements = replacements,
        fresh = replacements,
        readOnly = readOnly,
    )
}

private fun RemoteEvidence.canMoveTo(candidate: ReleaseCandidate, missing: Map<Long, String>): Boolean {
    if (unavailableAt != null) {
        if (!confirmed) return false
    } else if (missing[id] != url) {
        return false
    }
    return candidate.confirms(name, number, groups, corrected)
}

internal fun ReleaseCandidate.confirms(
    previous: String,
    sourceNumber: Double,
    credits: List<String>,
    corrected: Boolean = false,
): Boolean {
    val old = ChapterPosition(url, previous, sourceNumber, credits, ChapterMatch(corrected = corrected))
    return old.matchesRecord(position(), ChapterComparison.RECEIPT)
}

/** A busy download can keep using a link that resolves to the same address as the listing. */
internal fun RemoteMove.sameAddress(listing: RemoteListing) =
    addressKey(from, listing.origin) == addressKey(to, listing.origin)

// Keep every path, query and fragment byte. SharedLink's broader www and slash rules are for browsing.
private fun addressKey(url: String, origin: String?): String {
    if (origin != null && url.startsWith('/') && !url.startsWith("//")) return origin + url
    if (!url.contains("://")) return url
    val (authority, suffix) = absoluteAddress(url) ?: return url
    return authority + suffix
}
