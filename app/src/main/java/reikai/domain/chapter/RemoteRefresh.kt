package reikai.domain.chapter

import reikai.domain.library.StoredType
import java.net.URI
import java.net.URISyntaxException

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
)

data class ReleaseCandidate(
    val url: String,
    val name: String,
    val number: Double,
    val groups: List<String>,
    val order: Long? = null,
    val page: String? = null,
)

data class RemoteListing(
    val type: StoredType,
    val owner: Long,
    val source: String,
    val titleUrl: String,
    val complete: Boolean,
    val missing: List<SyncedChapter>,
    val arrivals: List<ReleaseCandidate>,
    val disputed: Set<String> = emptySet(),
)

data class RemoteMove(
    val id: Long,
    val from: String,
    val to: String,
    val order: Long? = null,
    val page: String? = null,
)

data class RemoteRefreshPlan(
    val retain: List<SyncedChapter>,
    val moves: List<RemoteMove>,
    val blocked: Set<String>,
    val keepUnread: Set<String> = emptySet(),
    val review: Set<Long> = emptySet(),
)

/**
 * Only an unambiguous change in how the same address is written can move a row. Labels, credits and
 * numbers veto a move. A backup can supply aliases, so a former address can only block one.
 */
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

    val origin = absoluteAddress(listing.titleUrl)?.first
    val claims = mutableMapOf<String, RemoteEvidence?>()
    val uncertainNumbers = hashSetOf<Float>()
    for (row in known) {
        if (row.unavailableAt != null || row.id in missing) uncertainNumbers += chapterNumberKey(row.number)
        val key = addressKey(row.url, origin)
        if (claims.containsKey(key)) claims[key] = null else claims[key] = row
        for (alias in row.aliases) {
            // A previous repair can leave this same URL with another spelling. Only a different
            // address needs a separate reservation against being reused by an unrelated release.
            val reserved = addressKey(alias, origin)
            if (reserved != key) claims[reserved] = null
        }
    }

    val blocked = listing.disputed.toMutableSet()
    val moves = mutableMapOf<Long, RemoteMove>()
    val keepUnread = mutableSetOf<String>()
    val destinations = listing.arrivals.groupBy { addressKey(it.url, origin) }
    for ((key, candidates) in destinations) {
        for (candidate in candidates) {
            if (chapterNumberKey(candidate.number) in uncertainNumbers) keepUnread += candidate.url
        }
        if (key !in claims) continue
        val candidate = candidates.singleOrNull()
        val prior = claims[key]
        if (candidate == null || prior == null || !listing.complete ||
            prior.url in listing.disputed || candidate.url in listing.disputed ||
            !prior.canMoveTo(candidate, missing)
        ) {
            candidates.mapTo(blocked) { it.url }
            continue
        }
        moves[prior.id] = RemoteMove(prior.id, prior.url, candidate.url, candidate.order, candidate.page)
    }
    return RemoteRefreshPlan(listing.missing.filterNot { it.id in moves }, moves.values.toList(), blocked, keepUnread)
}

private fun RemoteEvidence.canMoveTo(candidate: ReleaseCandidate, missing: Map<Long, String>): Boolean {
    if (unavailableAt != null) {
        if (!confirmed) return false
    } else if (missing[id] != url) {
        return false
    }
    return name.isNotBlank() && name == candidate.name && groups == candidate.groups &&
        (corrected || number == candidate.number)
}

// Keep every path, query and fragment byte. SharedLink's broader www and slash rules are for browsing.
private fun addressKey(url: String, origin: String?): String {
    if (origin != null && url.startsWith('/') && !url.startsWith("//")) return origin + url
    if (!url.contains("://")) return url
    val (authority, suffix) = absoluteAddress(url) ?: return url
    return authority + suffix
}

private fun absoluteAddress(url: String): Pair<String, String>? {
    val uri = try {
        URI(url)
    } catch (_: URISyntaxException) {
        return null
    }
    val scheme = uri.scheme?.lowercase() ?: return null
    if ((scheme != "https" && scheme != "http") || uri.rawUserInfo != null) return null
    val host = uri.host?.lowercase() ?: return null
    val port = when (uri.port) {
        -1, if (scheme == "https") 443 else 80 -> ""
        else -> ":${uri.port}"
    }
    val suffix = url.substringAfter("://").substring(uri.rawAuthority.length)
    return "$scheme://$host$port" to suffix
}
