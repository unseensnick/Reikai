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
    val match: ChapterMatch = ChapterMatch.Empty,
    val former: String? = null,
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
    val conflicts: Map<String, ReleaseCandidate> = emptyMap(),
) {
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
)

data class RemoteRefreshPlan(
    val retain: List<SyncedChapter>,
    val moves: List<RemoteMove>,
    val blocked: Set<String>,
    val keepUnread: Set<String> = emptySet(),
    val review: Set<Long> = emptySet(),
    val replacements: Set<String> = emptySet(),
    val fresh: Set<String> = emptySet(),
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

    val origin = absoluteAddress(listing.titleUrl)?.first
    val claims = mutableMapOf<String, RemoteEvidence?>()
    val destinations = listing.arrivals.groupBy { addressKey(it.url, origin) }
    val uncertainNumbers = mutableMapOf<Float, MutableList<RemoteEvidence>>()
    for (row in known) {
        if (row.id in missing && row.url !in listing.disputed) {
            uncertainNumbers.getOrPut(chapterNumberKey(row.number)) { mutableListOf() } += row
        }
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
    val keepUnread = mutableSetOf<String>()
    val previousLabels = mutableMapOf<Long, ChapterIdentity>()
    fun previous(row: RemoteEvidence) = previousLabels.getOrPut(row.id) {
        ChapterIdentity(row.name, row.number, row.match)
    }
    val nextLabels = mutableMapOf<ReleaseCandidate, ChapterIdentity>()
    fun incomingIdentity(row: ReleaseCandidate) = nextLabels.getOrPut(row) {
        ChapterIdentity(row.name, row.number, ChapterMatch.Empty)
    }
    for ((key, candidates) in destinations) {
        for (candidate in candidates) {
            val earlier = uncertainNumbers[chapterNumberKey(candidate.number)] ?: continue
            // A clearly different volume or installment is a release, even during a link rewrite.
            val incoming = incomingIdentity(candidate)
            if (earlier.size > MAX_VARIANTS || earlier.any {
                    it.url.editions() == candidate.url.editions() && previous(it).compatible(incoming)
                }
            ) {
                keepUnread += candidate.url
            }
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
    if (listing.complete && missing.isNotEmpty()) {
        // Index both sides, including still-listed copies. A unique missing row and a unique new
        // row are not sufficient if another active release is indistinguishable from either.
        val priorByLabel = known.groupBy { ReleaseLabel(it.name, it.number, it.groups) }
        val incoming = listing.arrivals.groupBy { ReleaseLabel(it.name, it.number, it.groups) }
        val named = mutableSetOf<Long>()
        val repeatedTitles by lazy(LazyThreadSafetyMode.NONE) { known.groupingBy { it.name }.eachCount() }
        val incomingTitles by lazy(LazyThreadSafetyMode.NONE) { listing.arrivals.groupingBy { it.name }.eachCount() }
        val origins = mutableMapOf<String, String?>()
        fun site(url: String) = origins.getOrPut(url) { addressOrigin(url, origin) }
        val pairs = incoming.mapNotNull { (label, entries) ->
            val next = entries.singleOrNull() ?: return@mapNotNull null
            val prior = priorByLabel[label]?.singleOrNull() ?: return@mapNotNull null
            val key = addressKey(next.url, origin)
            if (prior.id !in missing || prior.url in listing.disputed || prior.id in moves ||
                key in claims || destinations[key]?.size != 1 || next.url in blocked ||
                prior.aliases.contains(next.url) || !prior.canMoveTo(next, missing) ||
                !prior.identifies(next, previous(prior), incomingIdentity(next)) ||
                site(next.url) == null || site(prior.url) == null
            ) {
                return@mapNotNull null
            }
            // Without a printed number, require a unique title on both sides as well as a
            // second chapter that independently followed this route.
            if (previous(prior).exact == null) {
                if (repeatedTitles[prior.name] != 1 || incomingTitles[next.name] != 1) return@mapNotNull null
                named += prior.id
            }
            prior to next
        }
        val rewrites = pairs.groupBy { (prior, next) -> site(prior.url) to site(next.url) }
        val corroborated = rewrites.filterValues { entries ->
            entries.any { it.first.number != entries.first().first.number }
        }.keys
        // A title can restart without printing a season number. A handful of coincident
        // numbers in a new run cannot account for the disappearance of the old run.
        val proven = pairs.filter { (prior, next) ->
            // A generic number-only title with no credit is also how a volume restart looks.
            // It needs corroboration from another distinct chapter in the same rewrite.
            val route = site(prior.url) to site(next.url)
            val generic = prior.groups.isEmpty() && prior.name.isBareNumber()
            route in corroborated || (
                route.first == route.second && prior.id !in named && !generic &&
                    prior.url.selectors() == next.url.selectors()
                )
        }
        val accounted = moves.keys.count { it in missing }
        if (accounted + proven.size > missing.size / 2) {
            for ((prior, next) in proven) {
                moves[prior.id] = RemoteMove(prior.id, prior.url, next.url, next.order, next.page)
            }
        }
        // Renumbering and moving together permits review by title, never automatic transfer.
        val titles = known.filter { it.id in missing && it.name.isNotBlank() }.groupBy { it.name }
        for (next in listing.arrivals) {
            val prior = titles[next.name]?.singleOrNull() ?: continue
            if (prior.groups == next.groups && prior.url.editions() == next.url.editions() &&
                repeatedTitles[prior.name] == 1 && incomingTitles[next.name] == 1
            ) {
                keepUnread += next.url
            }
        }
        if ((keepUnread.size + accounted) * 2 < missing.size) keepUnread.clear()
    }
    return RemoteRefreshPlan(listing.missing.filterNot { it.id in moves }, moves.values.toList(), blocked, keepUnread)
}

private data class ReleaseLabel(val name: String, val number: Double, val groups: List<String>)

private val bareLabel = Regex("""(?i)^(?:(?:ch|chap|chapter|ep|episode)[. ]*#?)?[0-9]+(?:\.[0-9]+)?$""")

private fun String.isBareNumber() = bareLabel.matches(trim())

// A whole title can restart at one. Host and index agreement cannot outweigh an
// explicit edition change in the source path.
private val edition = Regex("""(?i)(?:^|[/ _-])(vol(?:ume)?|v|season|s|part|pt)[/ _.-]*(\d+(?:\.\d+)?)(?=[/ _.-]|$)""")

private val apiVersion = Regex("""(?i)(^|/)api/v[0-9]+(?=/|$)""")
private val chapterId = Regex("""(?i)(?:id|chapter_?id|chapter)=[0-9]+""")
private val fragmentId = Regex("""[0-9]+""")

private fun String.selectors() = substringAfter('?', "").substringBefore('#') to substringAfter('#', "")

// Preserve language, part and other selectors verbatim. Only a simple ID can be
// corroborated by the rest of a rewrite.
private fun String.fixedSelectors(): Pair<List<String>, String> {
    val (query, fragment) = selectors()
    return query.split('&').filterNot { it.isEmpty() || chapterId.matches(it) } to
        fragment.takeUnless(fragmentId::matches).orEmpty()
}

private fun String.editions() = edition.findAll(
    // Decode only for edition detection. Address ownership still uses the original string.
    try {
        URI(replace(" ", "%20")).path
    } catch (_: URISyntaxException) {
        null
    }?.replace(apiVersion, "$1api") ?: substringBefore('?').substringBefore('#'),
).map {
    val kind = it.groupValues[1].first().lowercaseChar()
    kind to it.groupValues[2].trimStart('0')
}.toList()

private fun RemoteEvidence.identifies(
    next: ReleaseCandidate,
    old: ChapterIdentity,
    incoming: ChapterIdentity,
): Boolean {
    if (!number.isFinite() || !isRecognizedChapterNumber(number)) return false
    if (!old.compatible(incoming) || old.volume != incoming.volume) return false
    if (old.exact == "" || old.exact != incoming.exact) return false
    // Changing a language or part selector is not evidence of a renamed path.
    val from = url.editions()
    val to = next.url.editions()
    return from == to && url.fixedSelectors() == next.url.fixedSelectors()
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

private fun addressOrigin(url: String, origin: String?): String? {
    if (url.isBlank() || url.startsWith("//") || (' ' in url && '/' !in url)) return null
    val uri = try {
        URI(url.replace(" ", "%20"))
    } catch (_: URISyntaxException) {
        return null
    }
    if (uri.isAbsolute) return absoluteAddress(url)?.first
    return if (uri.rawPath.isNullOrEmpty()) null else origin.orEmpty()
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
        URI(url.replace(" ", "%20"))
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
