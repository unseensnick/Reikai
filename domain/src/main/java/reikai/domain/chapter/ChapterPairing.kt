package reikai.domain.chapter

import java.net.URI
import java.net.URISyntaxException

enum class ChapterComparison { REFRESH, RESTORE, MIGRATE, CROSS_SOURCE, PREVIEW, RECEIPT }

class ChapterPairing(
    val pairs: Map<ChapterPosition, ChapterPosition>,
    val corrections: Set<String>,
    val incomplete: Set<String>,
    val copies: Map<ChapterPosition, List<ChapterPosition>>,
    val uncertain: Set<String>,
)

/** Receipts and isolated backup records have no list to establish order or infer a new address. */
fun ChapterPosition.matchesRecord(other: ChapterPosition, mode: ChapterComparison): Boolean =
    matchChapters(listOf(this), listOf(other), complete = false, comparison = mode).pairs.isNotEmpty()

/** Reserve both endpoints before allowing a reused address to inherit anything. */
fun matchChapters(
    before: List<ChapterPosition>,
    after: List<ChapterPosition>,
    complete: Boolean = true,
    comparison: ChapterComparison = ChapterComparison.REFRESH,
    titleUrl: String = "",
    reordered: Boolean = false,
): ChapterPairing {
    if (comparison == ChapterComparison.RECEIPT) {
        val a = before.single()
        val b = after.single()
        val confirmed = a.url == b.url && a.name.isNotBlank() && a.name == b.name && a.groups == b.groups &&
            (a.identity.match.corrected || sameSourceNumber(a.number, b.number))
        val pairs = if (confirmed) mapOf(a to b) else emptyMap()
        return ChapterPairing(pairs, emptySet(), emptySet(), emptyMap(), emptySet())
    }
    val uncertain = mutableSetOf<String>()
    val copies = mutableMapOf<ChapterPosition, List<ChapterPosition>>()
    val pairs = mutableMapOf<ChapterPosition, ChapterPosition>()
    val corrections = mutableSetOf<String>()
    val incomplete = mutableSetOf<String>()
    val restore = comparison == ChapterComparison.RESTORE
    val crossSource = comparison == ChapterComparison.CROSS_SOURCE
    val linked = restore || comparison == ChapterComparison.REFRESH
    val shifted = complete && linked && positionsShifted(before, after)
    val old = before.associateBy { it.url }
    val now = after.associateBy { it.url }
    val names = after.groupBy { it.name }
    val prior = before.groupBy { it.name }
    val taken = mutableSetOf<ChapterPosition>()
    val origin = absoluteAddress(titleUrl)?.first
    val moves = mutableListOf<Pair<ChapterPosition, ChapterPosition>>()
    val conflicts = mutableMapOf<Float, ChapterConflicts>()
    fun index(rows: List<ChapterPosition>) = rows.groupBy {
        chapterNumberKey(it.number).also { key -> conflicts.getOrPut(key, ::ChapterConflicts).include(it.identity) }
    }
    val left = index(before)
    val right = index(after)
    val alignment by lazy(LazyThreadSafetyMode.NONE) { ChapterAlignment(before, after, left, right) }

    // A terminal path component that enumerates the whole list is a slot, even when its
    // parent looks like an edition marker. Other path components and selectors still count.
    fun slots(rows: List<ChapterPosition>): Boolean {
        if (rows.size < 2) return false
        val seen = hashSetOf<Int>()
        return rows.all {
            val slot = it.url.substringAfterLast('/').toIntOrNull() ?: return@all false
            slot in rows.indices && seen.add(slot) && it.number == slot + 1.0 && it.identity.exact.isNullOrEmpty()
        }
    }
    val indexed = linked && complete && slots(before) && slots(after)
    val shared = commonEditions(titleUrl, before.map { it.url }, after.map { it.url })
    fun accept(a: ChapterPosition, b: ChapterPosition) {
        if (a !in pairs && taken.add(b)) pairs[a] = b
    }
    if (complete && !shifted) {
        for (a in before) {
            if (a.name.isBlank()) continue
            val bucket = chapterNumberKey(a.number)
            val group = left.getValue(bucket)
            val choices = right[bucket].orEmpty()
            val byName = names[a.name]?.singleOrNull()?.takeIf {
                prior[a.name]?.size == 1 && a.identity.exact.isNullOrEmpty() && !a.name.isBareNumber() &&
                    a.identity.compatible(it.identity, titleAnchor = true)
            }
            val conflict = conflicts.getValue(bucket)
            val b = byName ?: if (group.size <= MAX_VARIANTS && choices.size <= MAX_VARIANTS &&
                isRecognizedChapterNumber(a.number)
            ) {
                a.bestMatch(choices, conflict)?.takeIf { it.bestMatch(group, conflict) === a }
            } else {
                null
            }
            if (b == null) continue
            if (!crossSource && !a.url.sameEdition(b.url, shared) &&
                !(indexed && a.url.substringBeforeLast('/') == b.url.substringBeforeLast('/'))
            ) {
                continue
            }
            if (!linked) {
                accept(a, b)
            } else if (a.url != b.url && (a.name == b.name || (a.url !in now && b.url !in old))) {
                moves += a to b
            }
        }
        val routes = moves.groupBy { (a, b) -> addressOrigin(a.url, origin) to addressOrigin(b.url, origin) }
        for ((route, entries) in routes) {
            if (route.first == null || route.second == null) continue
            val corroborated = alignment.majority && entries.any { it.first.number != entries.first().first.number }
            for ((a, b) in entries) {
                val exact = a.name == b.name && a.groups == b.groups
                val independent = route.first == route.second && exact && a.url.selectors() == b.url.selectors() &&
                    (!a.name.isBareNumber() || a.groups.isNotEmpty())
                val occupied = a.url in now || b.url in old
                if (occupied && (!independent || a.name.isBareNumber())) continue
                if (!independent && !(corroborated && (exact || alignment.aligned))) continue
                if (!occupied && a.identity.exact != null && !alignment.sameText && !restore) continue
                accept(a, b)
            }
        }
    }
    if (!linked) {
        fun List<ChapterPosition>.singleLanguage() = mapNotNullTo(hashSetOf()) { it.identity.language }.size <= 1
        val translated = alignment.aligned && before.singleLanguage() && after.singleLanguage()
        val namesOnly = pairs.keys.filter { it.identity.exact.isNullOrEmpty() }
        var balance = namesOnly.size
        // A number votes once regardless of how many copies carry it. A supplied
        // position in a title-only series is not a second, contradictory vote.
        for ((key, group) in left) {
            val choices = right[key] ?: continue
            val conflict = conflicts.getValue(key)
            val printed = group.filterNot { it.identity.exact.isNullOrEmpty() }
            val numbered = choices.filterNot { it.identity.exact.isNullOrEmpty() }
            var agrees = printed.any { it in pairs }
            if (group.size <= MAX_VARIANTS && choices.size <= MAX_VARIANTS && !conflict.multipleVolumes) {
                for (b in choices) {
                    if (!alignment.aligned && !(group.size > 1 && group.all { it.name == b.name })) continue
                    if (!b.ordinaryNumber() || conflict.ambiguous(b.identity) || !group.all {
                            it.ordinaryNumber() && it.alignedNumber == b.alignedNumber &&
                                !conflict.ambiguous(it.identity) &&
                                (translated || it.identity.language == b.identity.language) &&
                                (crossSource || it.url.sameEdition(b.url))
                        }
                    ) {
                        continue
                    }
                    if (group.any { it.identity.compatible(b.identity) }) agrees = true
                    if (group.size == 1 && choices.size == 1) accept(group.single(), b) else copies[b] = group
                }
            }
            if (printed.isNotEmpty() && numbered.isNotEmpty()) balance += if (agrees) 1 else -1
        }
        if (balance < 0) pairs.keys.removeAll(namesOnly.toSet())
        if (comparison == ChapterComparison.PREVIEW) {
            pairs.entries.removeAll { (a, b) ->
                !alignment.majority || !isRecognizedChapterNumber(a.number) || !a.identity.compatible(b.identity)
            }
        }
    } else {
        // A reused slot is not a permanent link. Require either an observed shift or a recorded one.
        val movingSlots = indexed && (reordered || pairs.isNotEmpty())
        val max = before.maxOfOrNull { it.number } ?: -1.0
        val incomingMax = after.maxOfOrNull { it.number } ?: -1.0
        val changes = mutableMapOf<ChapterPosition, ChapterPosition>()
        var changed = 0
        for (a in before) {
            val b = now[a.url] ?: continue
            if (a in pairs || b in taken) continue
            if (shifted || a.name == b.name) {
                accept(a, b)
                continue
            }
            if (movingSlots) continue
            // An unvisited page can contain another copy of either caption. A partial source page
            // cannot prove a move. In a disputed backup a possible swap must still veto import.
            val unique = a.name.isNotBlank() && names[a.name]?.size == 1 && prior[a.name]?.size == 1
            if (unique && (complete || restore)) {
                changed++
                continue
            }
            val change = labelChange(a.name, b.name)
            val compatible = change == LabelChange.NONE || change == LabelChange.INCOMPLETE
            if (change == LabelChange.INCOMPLETE && (!complete || b.name.isBlank() || a.identity.volume != null)) {
                incomplete += a.url
            }
            if (!complete) {
                val edited = a.identity.match.corrected || b.identity.match.corrected
                val corroborated = edited || sameSourceNumber(a.number, b.number)
                if (compatible && (!restore || corroborated)) accept(a, b)
                continue
            }
            // Only a source refresh records review and Undo for edition changes.
            if (change == LabelChange.EDITION && restore) continue
            val gainedNumber = a.number != b.number && b.identity.exact != null && a.name.isNotBlank() &&
                a.name.trim().equals(releaseTitle(b.name.lowercase()), ignoreCase = true)
            if (gainedNumber || (compatible && !(a.identity.exact == null && b.name.isBareNumber()))) {
                if (gainedNumber) corrections += a.url
                accept(a, b)
                continue
            }
            changed++
            if ((WrittenLabel(b.name).number?.toDoubleOrNull() ?: -1.0) > max) continue
            if (restore && (WrittenLabel(a.name).number?.toDoubleOrNull() ?: -1.0) > incomingMax) continue
            changes[a] = b
        }
        if (changed <= 1 || changed <= before.size / 2) {
            corrections += changes.keys.map { it.url }
            pairs.putAll(changes)
        }
    }
    if (linked && !restore && complete && before.isNotEmpty()) {
        val missing = before.filter { it.url !in now && pairs[it]?.url !in old }
        val lost = missing.toHashSet()
        val lostNumbers = missing.mapTo(hashSetOf()) { chapterNumberKey(it.number) }
        for (b in after) {
            if (b.url in old) continue
            val group = left[chapterNumberKey(b.number)].orEmpty()
            val unique = prior[b.name]?.singleOrNull()
            val sameTitle = b.name.isNotBlank() && unique != null && unique in lost &&
                names[b.name]?.size == 1 && unique.url.sameEditionPath(b.url)
            val sameNumber = if (group.size > MAX_VARIANTS) {
                chapterNumberKey(b.number) in lostNumbers
            } else {
                group.any {
                    (it in lost || (it.name == b.name && it !in pairs)) && it.url.sameEditionPath(b.url) &&
                        it.identity.compatible(b.identity)
                }
            }
            if (sameTitle || sameNumber) uncertain += b.url
            if (alignment.aligned && alignment.sameText && group.size in 2..MAX_VARIANTS && b.url in uncertain &&
                !b.identity.exact.isNullOrEmpty() && group.all {
                    it in lost && it !in pairs && it.name == b.name && it.url.sameEdition(b.url) &&
                        addressOrigin(it.url, origin) == addressOrigin(b.url, origin) &&
                        it.identity.compatible(b.identity)
                }
            ) {
                copies[b] = group
            }
        }
        val count = missing.count { it in pairs }
        if (count + copies.size <= missing.size / 2) {
            pairs.keys.removeAll { it in lost && it.identity.exact != null }
            copies.clear()
        }
        if ((uncertain.size + count) * 2 < missing.size) uncertain.clear()
    }
    return ChapterPairing(pairs, corrections, incomplete, copies, uncertain)
}

fun sameSourceNumber(a: Double, b: Double): Boolean {
    val rounded = chapterNumberKey(a).toDouble()
    return a == b || (rounded == chapterNumberKey(b).toDouble() && (a == rounded || b == rounded))
}

private fun ChapterPosition.ordinaryNumber(): Boolean =
    !identity.extra && !identity.partial && !identity.match.corrected &&
        number > 0 && number % 1 == 0.0 && alignedNumber?.toDoubleOrNull() == number

private fun ChapterPosition.bestMatch(
    choices: List<ChapterPosition>,
    conflicts: ChapterConflicts,
): ChapterPosition? {
    if (identity.exact.isNullOrEmpty() || conflicts.ambiguous(identity)) return null
    var best: ChapterPosition? = null
    var score = -1
    for (other in choices) {
        val corrected = identity.match.corrected || other.identity.match.corrected
        if (other.identity.exact.isNullOrEmpty() || conflicts.ambiguous(other.identity) ||
            !identity.compatible(other.identity) || !compatibleReleaseNames(name, other.name, corrected)
        ) {
            continue
        }
        val rank = (if (name.trim().equals(other.name.trim(), ignoreCase = true)) 2 else 0) +
            (if (groups.isNotEmpty() && groups == other.groups) 1 else 0)
        if (rank >= score) {
            best = if (rank == score) null else other
            score = rank
        }
    }
    return best
}

private fun String.sameEditionPath(other: String) = editions() == other.editions()

private fun String.sameEdition(other: String, shared: Set<Pair<Char, String>> = emptySet()) =
    fixedSelectors() == other.fixedSelectors() && editions().filterNot { it in shared } ==
        other.editions().filterNot { it in shared }

private fun commonEditions(title: String, old: List<String>, new: List<String>): Set<Pair<Char, String>> {
    fun common(urls: List<String>) = if (urls.size < 2) {
        emptySet()
    } else {
        urls.map { it.editions().toSet() }.reduce { a, b -> a.intersect(b) }
    }
    val a = common(old)
    val b = common(new)
    return (title.editions().toSet() + a + b).filterNot { (kind, _) ->
        a.any { it.first == kind && it !in b } && b.any { it.first == kind && it !in a }
    }.toSet()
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
    parsedAddress()?.path?.replace(apiVersion, "$1api") ?: substringBefore('?').substringBefore('#'),
).map {
    val kind = it.groupValues[1].first().lowercaseChar()
    kind to it.groupValues[2].trimStart('0')
}.toList()

private fun String.parsedAddress() = try {
    URI(replace(" ", "%20"))
} catch (_: URISyntaxException) {
    null
}

private fun addressOrigin(url: String, origin: String?): String? {
    if (url.isBlank() || url.startsWith("//") || (' ' in url && '/' !in url)) return null
    val uri = url.parsedAddress() ?: return null
    if (uri.isAbsolute) return absoluteAddress(url)?.first
    return if (uri.rawPath.isNullOrEmpty()) null else origin.orEmpty()
}

fun absoluteAddress(url: String): Pair<String, String>? {
    val uri = url.parsedAddress() ?: return null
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
