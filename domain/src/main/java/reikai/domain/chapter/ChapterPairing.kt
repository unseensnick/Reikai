package reikai.domain.chapter

import java.net.URI
import java.net.URISyntaxException

class ChapterPairing(
    val pairs: Map<ChapterPosition, ChapterPosition>,
    val copies: Map<ChapterPosition, List<ChapterPosition>> = emptyMap(),
    val uncertain: Set<String> = emptySet(),
)

/** A receipt verifies the specific release named at the time of a file operation. */
fun ChapterPosition.matchesReceipt(other: ChapterPosition): Boolean =
    url == other.url && name.isNotBlank() && name == other.name && groups == other.groups &&
        (identity.match.corrected || sameSourceNumber(number, other.number))

/** At the same address a supplied sort position cannot establish that two labels agree. */
fun ChapterPosition.confirmsLabel(other: ChapterPosition): Boolean {
    if (name == other.name) return true
    if (WrittenLabel(name).number == null || WrittenLabel(other.name).number == null) return false
    return when (labelChange(name, other.name)) {
        LabelChange.NONE, LabelChange.INCOMPLETE -> true
        LabelChange.NUMBER, LabelChange.EDITION -> false
    }
}

private val ChapterPosition.written get() = identity.exact?.takeIf { it.isNotEmpty() }
private val ChapterPosition.episode get() = written ?: name.takeIf { it.isNotBlank() }

private class Address(row: ChapterPosition, origin: String?, shared: Set<Pair<Char, String>>) {
    val site = addressOrigin(row.url, origin)
    val path = absoluteAddress(row.url)?.first.orEmpty() to
        row.url.parsedAddress()?.path?.trimEnd('/')?.substringBeforeLast('/', "")
    val selectors = row.url.fixedSelectors()
    val editions = row.url.editions().filterNot { it in shared }
    private val named by lazy(LazyThreadSafetyMode.NONE) { row.name.editionsNamed() }

    /** A volume or part only one link shows is no difference where both names already say it. */
    fun sameEdition(other: Address): Boolean {
        if (selectors != other.selectors) return false
        if (editions == other.editions) return true
        val confirmed = named intersect other.named
        return editions.filterNot { it in confirmed } == other.editions.filterNot { it in confirmed }
    }
}

/** An address still in use always keeps its owner. Pair only vacant addresses, consuming
 * both ends of each reciprocal match before trying less specific evidence. */
fun matchChapters(
    before: List<ChapterPosition>,
    after: List<ChapterPosition>,
    complete: Boolean = true,
    titleUrl: String = "",
): ChapterPairing = matchChapters(before, after, complete, titleUrl) { a, b ->
    compatibleReleaseNames(a.name, b.name, false)
}

/** A reader can confirm a translated caption when the written number has a single owner. */
fun previewChapterLinks(before: List<ChapterPosition>, after: List<ChapterPosition>, titleUrl: String): ChapterPairing {
    val old = before.groupingBy { it.written }.eachCount()
    val new = after.groupingBy { it.written }.eachCount()
    return matchChapters(before, after, true, titleUrl) { a, b ->
        compatibleReleaseNames(a.name, b.name, false) ||
            (old[a.written] == 1 && new[b.written] == 1 && a.identity.extra == b.identity.extra)
    }
}

private fun matchChapters(
    before: List<ChapterPosition>,
    after: List<ChapterPosition>,
    complete: Boolean,
    titleUrl: String,
    acceptsTitle: (ChapterPosition, ChapterPosition) -> Boolean,
): ChapterPairing {
    val old = before.associateBy { it.url }
    val now = after.associateBy { it.url }
    val pairs = mutableMapOf<ChapterPosition, ChapterPosition>()
    for (a in before) {
        val b = now[a.url] ?: continue
        if (complete || a.confirmsLabel(b)) pairs[a] = b
    }
    if (!complete || pairs.size == before.size || pairs.size == after.size) return ChapterPairing(pairs)

    val gone = before.filter { it.url !in now }
    val fresh = after.filter { it.url !in old }
    val shared = commonEditions(before, after)
    val origin = absoluteAddress(titleUrl)?.first
    val addresses = (before + fresh).associateWith { Address(it, origin, shared) }
    fun ChapterPosition.address() = addresses.getValue(this)
    fun route(a: ChapterPosition, b: ChapterPosition) = a.address().site to b.address().site
    fun paths(a: ChapterPosition, b: ChapterPosition) = a.address().path to b.address().path

    // Two paths offering an episode side by side already represent separate runs.
    val present = pairs.keys.groupBy { it.episode }
    val parallel = buildSet {
        for (a in gone) {
            val key = a.episode ?: continue
            for (b in present[key].orEmpty()) {
                if (a.address().path != b.address().path && a.sameInstallment(b)) add(paths(a, b))
            }
        }
    }
    fun valid(a: ChapterPosition, b: ChapterPosition) = a.sameInstallment(b) &&
        a.address().site != null && b.address().site != null &&
        a.address().sameEdition(b.address()) && paths(a, b) !in parallel

    val matched = mutableMapOf<ChapterPosition, ChapterPosition>()
    val used = hashSetOf<ChapterPosition>()
    fun <K> pair(key: (ChapterPosition) -> K?, accepts: (ChapterPosition, ChapterPosition) -> Boolean) {
        val left = gone.filterNot { it in matched }.groupBy(key)
        val right = fresh.filterNot { it in used }.groupBy(key)
        for ((k, sources) in left) {
            if (k == null) continue
            val targets = right[k] ?: continue
            for (b in targets) {
                val a = sources.singleOrNull { accepts(it, b) } ?: continue
                if (targets.singleOrNull { accepts(a, it) } !== b) continue
                matched[a] = b
                used += b
            }
        }
    }
    fun numbered(a: ChapterPosition, b: ChapterPosition) =
        valid(a, b) && compatibleReleaseNames(a.name, b.name, false)
    // A "Prologue" the source still lists may belong to another book, and nothing in the name tells which one moved.
    val listedTitles = pairs.keys.mapNotNullTo(hashSetOf()) { row -> row.name.takeIf { row.written == null } }
    pair({ it.name.takeIf(String::isNotBlank) }) { a, b -> valid(a, b) && a.name !in listedTitles }
    pair({ row -> row.written?.let { it to row.groups } }, ::numbered)
    pair({ it.written }) { a, b -> valid(a, b) && acceptsTitle(a, b) }

    val incoming = fresh.groupBy { it.written }
    // Only what no name settled can show that a path was given to other chapters.
    val conflicting = buildSet {
        for (a in gone) {
            if (a in matched) continue
            val number = a.written ?: continue
            for (b in incoming[number].orEmpty()) {
                if (b !in used && a.sameInstallment(b) && !acceptsTitle(a, b)) add(paths(a, b))
            }
        }
    }
    val routes = matched.entries.groupBy({ (a, b) -> route(a, b) }, { it.key.episode })
        .mapValues { (_, episodes) -> episodes.filterNotNull().distinct().size }
    for ((a, b) in matched) {
        val sites = route(a, b)
        if ((sites.first == sites.second && paths(a, b) !in conflicting) || routes.getValue(sites) >= 2) {
            pairs[a] = b
        }
    }

    // Duplicate read marks and notification suppression do not transfer ownership.
    val uncertain = mutableSetOf<String>()
    val copies = mutableMapOf<ChapterPosition, List<ChapterPosition>>()
    val byNumber = gone.groupBy { it.written }
    val byName = gone.groupBy { it.name }
    for (b in fresh) {
        val group = byNumber[b.written].orEmpty()

        // One already followed to its new link is not missing, so this number is its own chapter
        fun possible(a: ChapterPosition) =
            a !in pairs && (
                !isRecognizedChapterNumber(a.number) || !isRecognizedChapterNumber(b.number) ||
                    sameSourceNumber(a.number, b.number)
                ) &&
                paths(a, b) !in parallel && a.url.sameEditionPath(b.url)
        if ((b.name.isNotBlank() && byName[b.name].orEmpty().any(::possible)) ||
            (b.written != null && group.any { possible(it) && it.identity.compatible(b.identity) })
        ) {
            uncertain += b.url
        }
        // One chapter split between several uploads is as sure as several, unless the path went to other chapters
        val isSplit = group.size == 1 && incoming[b.written].orEmpty().count { it.name == b.name } > 1 &&
            paths(group.single(), b) !in conflicting
        if (b.written != null && (isSplit || group.size in 2..MAX_VARIANTS) && group.all {
                it !in pairs && it.name == b.name && valid(it, b) && it.address().site == b.address().site
            }
        ) {
            copies[b] = group
        }
    }
    return ChapterPairing(pairs, copies, uncertain)
}

fun sameSourceNumber(a: Double, b: Double): Boolean {
    val rounded = chapterNumberKey(a).toDouble()
    return a == b || (rounded == chapterNumberKey(b).toDouble() && (a == rounded || b == rounded))
}

private fun String.sameEditionPath(other: String) = editions() == other.editions()

// A marker most of a listing carries can be part of the series' slug, unless either listing also has another
// of its kind or the same chapter without it, which makes it tell chapters apart.
private fun commonEditions(old: List<ChapterPosition>, new: List<ChapterPosition>): Set<Pair<Char, String>> {
    val lists = listOf(old, new).map { rows -> rows.associateWith { it.url.editions().toSet() } }
    val values = lists.flatMap { it.values.flatten() }.groupBy({ it.first }, { it.second })
    return lists.flatMapTo(hashSetOf()) { rows ->
        rows.values.flatten().groupingBy { it }.eachCount()
            .filterValues { it >= 2 && it * 2 > rows.size }.keys
            .filter { marker ->
                val with = rows.filterValues { marker in it }.keys.mapTo(hashSetOf()) { it.episode }
                values.getValue(marker.first).distinct().size == 1 &&
                    rows.none { (row, editions) -> marker !in editions && row.episode != null && row.episode in with }
            }
    }
}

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

// Decode only for edition detection. Address ownership still uses the original string.
private fun String.editions() =
    (parsedAddress()?.path?.replace(apiVersion, "$1api") ?: substringBefore('?').substringBefore('#')).findEditions()

private fun String.findEditions() = edition.findAll(this).map {
    val kind = it.groupValues[1].first().lowercaseChar()
    kind to it.groupValues[2].trimStart('0')
}.toList()

private val nameMark = Regex("""[^\p{L}\d.]+""")

private fun String.editionsNamed() = nameMark.replace(this, " ").findEditions().toSet()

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
