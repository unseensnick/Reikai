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
    val read: Boolean = false,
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
    val changes: Map<String, ReleaseCandidate> = emptyMap(),
    val surviving: Map<String, ReleaseCandidate> = emptyMap(),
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
    val readOnly = mutableSetOf<String>()
    val previousLabels = mutableMapOf<Long, ChapterIdentity>()
    fun previous(row: RemoteEvidence) = previousLabels.getOrPut(row.id) {
        ChapterIdentity(row.name, row.number, row.match)
    }
    val nextLabels = mutableMapOf<ReleaseCandidate, ChapterIdentity>()
    fun incomingIdentity(row: ReleaseCandidate) = nextLabels.getOrPut(row) {
        ChapterIdentity(row.name, row.number, ChapterMatch.Empty)
    }
    // A title slug shared across a complete list is not a chapter edition.
    val title = listing.titleUrl.editions().toSet()
    fun common(urls: List<String>): Set<Pair<Char, String>> =
        if (!listing.complete || urls.size < 2) {
            emptySet()
        } else {
            urls.map { it.editions().toSet() }.reduce { a, b -> a.intersect(b) }
        }
    val before = common(known.filter { it.unavailableAt == null }.map { it.url })
    val after = common(
        listing.arrivals.map { it.url } +
            known.filter { it.unavailableAt == null && it.id !in missing }.map { it.url },
    )
    // A one-sided slug can be part of the title. Two distinct seasons cannot.
    val shared = (title + before + after).filterNot { (kind, _) ->
        before.any { it.first == kind && it !in after } && after.any { it.first == kind && it !in before }
    }
    fun editions(url: String) = url.editions().filterNot { it in shared }
    for ((key, candidates) in destinations) {
        for (candidate in candidates) {
            val earlier = uncertainNumbers[chapterNumberKey(candidate.number)] ?: continue
            // A clearly different volume or installment is a release, even during a link rewrite.
            val incoming = incomingIdentity(candidate)
            if (earlier.size > MAX_VARIANTS || earlier.any {
                    editions(it.url) == editions(candidate.url) && previous(it).compatible(incoming)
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
        val live = known.filter { it.unavailableAt == null }
        val from = live.filter { it.id in missing && it.url !in listing.disputed }
        val unchanged = live.filter { it.id !in missing }
        val current = unchanged.map { old ->
            listing.surviving[old.url]?.let { it.name to incomingIdentity(it) } ?: (old.name to previous(old))
        }
        val alignment = ChapterAlignment(
            live.map { it.name to previous(it) },
            current + listing.arrivals.map { it.name to incomingIdentity(it) },
        )
        val byNumber = live.groupBy { chapterNumberKey(it.number) }
        val incoming = listing.arrivals.groupBy { chapterNumberKey(it.number) }
        val names = live.groupingBy { it.name }.eachCount()
        val newNames = listing.arrivals.groupingBy { it.name }.eachCount()
        val destinationsByNumber = current.groupingBy { chapterNumberKey(it.second.number) }.eachCount()
        val pairs = mutableListOf<Pair<RemoteEvidence, ReleaseCandidate>>()
        for (prior in from) {
            if (prior.id in moves || prior.name.isBlank()) continue
            val number = chapterNumberKey(prior.number)
            val group = byNumber.getValue(number)
            val choices = incoming[number] ?: continue
            if (group.size > MAX_VARIANTS || choices.size > MAX_VARIANTS) continue
            val next = if (group.size == 1 && choices.size == 1 && number !in destinationsByNumber) {
                choices.single()
            } else {
                // Never choose between two indistinguishable uploads for file ownership.
                val volume = previous(prior).volume
                if (group.count { it.groups == prior.groups && previous(it).volume == volume } != 1) continue
                choices.singleOrNull { it.groups == prior.groups && incomingIdentity(it).volume == volume } ?: continue
            }
            val key = addressKey(next.url, origin)
            if (key in claims || destinations[key]?.size != 1 || next.url in blocked ||
                next.url in prior.aliases
            ) {
                continue
            }
            val old = previous(prior)
            val label = incomingIdentity(next)
            if (!prior.number.isFinite() || !isRecognizedChapterNumber(prior.number) ||
                !old.compatible(label) || old.exact == "" || old.exact != label.exact ||
                prior.url.fixedSelectors() != next.url.fixedSelectors() || editions(prior.url) != editions(next.url)
            ) {
                continue
            }
            if (old.exact == null && (names[prior.name] != 1 || newNames[next.name] != 1)) continue
            val exact = prior.name == next.name && prior.groups == next.groups
            if (!exact && !alignment.aligned) continue
            pairs += prior to next
        }
        val routes = pairs.groupBy { (a, b) -> addressOrigin(a.url, origin) to addressOrigin(b.url, origin) }
        val proven = routes.flatMap { (route, entries) ->
            when {
                route.first == null || route.second == null -> emptyList()
                entries.any { it.first.number != entries.first().first.number } && alignment.majority -> entries
                route.first != route.second -> emptyList()
                else -> entries.filter { (prior, next) ->
                    prior.name == next.name && prior.groups == next.groups && previous(prior).exact != null &&
                        (prior.groups.isNotEmpty() || !prior.name.isBareNumber()) &&
                        prior.url.selectors() == next.url.selectors()
                }
            }
        }
        val accounted = moves.keys.count { it in missing }
        var agreed = 0
        // All copies agree on read state. Keep bookmarks, page positions and files on their owners.
        if (alignment.aligned && alignment.sameText) {
            for ((number, choices) in incoming) {
                val group = byNumber[number] ?: continue
                if (group.size !in 2..MAX_VARIANTS || choices.size !in 1..MAX_VARIANTS ||
                    number in destinationsByNumber || group.any {
                        !it.read || it.id !in missing || it.id in moves || it.url in listing.disputed
                    }
                ) {
                    continue
                }
                val initial = readOnly.size
                for (next in choices) {
                    val key = addressKey(next.url, origin)
                    if (next.url !in keepUnread || next.url in blocked || key in claims ||
                        destinations[key]?.size != 1 || next.name.isBlank()
                    ) {
                        continue
                    }
                    val label = incomingIdentity(next)
                    val route = addressOrigin(next.url, origin) ?: continue
                    if (!label.exact.isNullOrEmpty() && group.all { prior ->
                            prior.name == next.name && previous(prior).compatible(label) &&
                                previous(prior).exact == label.exact && addressOrigin(prior.url, origin) == route &&
                                prior.url.fixedSelectors() == next.url.fixedSelectors() &&
                                editions(prior.url) == editions(next.url)
                        }
                    ) {
                        readOnly += next.url
                    }
                }
                agreed += minOf(group.size, readOnly.size - initial)
            }
        }
        if (accounted + proven.size + agreed > from.size / 2 && alignment.sameText) {
            for ((prior, next) in proven) {
                moves[prior.id] = RemoteMove(prior.id, prior.url, next.url, next.order, next.page)
            }
        } else {
            readOnly.clear()
        }
        val titles = from.filter { it.name.isNotBlank() }.associateBy { it.name }
        for (next in listing.arrivals) {
            val prior = titles[next.name] ?: continue
            if (names[prior.name] == 1 && newNames[next.name] == 1 && editions(prior.url) == editions(next.url)) {
                keepUnread += next.url
            }
        }
        if ((keepUnread.size + accounted) * 2 < from.size) keepUnread.clear()
    }
    if (listing.conflicts.isNotEmpty()) {
        // A permanent archive of yesterday's latest is not another new release.
        val archived = known.filter { it.id in missing && it.url in listing.conflicts }
            .mapTo(hashSetOf()) { Triple(chapterNumberKey(it.number), it.name, it.groups) }
        for (next in listing.arrivals) {
            if (Triple(chapterNumberKey(next.number), next.name, next.groups) in archived) keepUnread += next.url
        }
    }
    return RemoteRefreshPlan(
        listing.missing.filterNot {
            it.id in moves
        },
        moves.values.toList(),
        blocked,
        keepUnread,
        readOnly = readOnly,
    )
}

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
