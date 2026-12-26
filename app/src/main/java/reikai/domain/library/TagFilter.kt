package reikai.domain.library

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.serialization.Serializable
import tachiyomi.core.common.preference.TriState
import tachiyomi.domain.manga.model.applyFilter

/**
 * The library's tag filter, for both content types: tags a series must carry ([include], all of them when
 * [includeAll], else any) and tags it must not ([exclude], dropped when it has all of them with [excludeAll],
 * else any), plus [noTags] for series without a tag. Tags are stored and compared as [tagKey]s.
 */
@Serializable
data class TagFilter(
    val include: Set<String> = emptySet(),
    val exclude: Set<String> = emptySet(),
    val includeAll: Boolean = false,
    val excludeAll: Boolean = false,
    val noTags: TriState = TriState.DISABLED,
) {
    val isActive: Boolean get() = include.isNotEmpty() || exclude.isNotEmpty() || noTags != TriState.DISABLED

    /** Whether a series showing [tags] passes. */
    fun matches(tags: Collection<String>): Boolean = matchesKeys(tagKeys(tags))

    /** [matches] over a series' [tagKeys], for a caller testing one series against many filters. */
    fun matchesKeys(keys: Set<String>): Boolean {
        if (!applyFilter(noTags) { keys.isEmpty() }) return false
        val excluded = exclude.isNotEmpty() && if (excludeAll) keys.containsAll(exclude) else exclude.any { it in keys }
        if (excluded) return false
        return include.isEmpty() || if (includeAll) keys.containsAll(include) else include.any { it in keys }
    }

    /** This filter as the library reads it: a tag chosen before it became an alias means the tag it now reads as. */
    fun through(aliases: TagAliases): TagFilter = copy(
        include = include.mapTo(HashSet(), aliases::resolveKey),
        exclude = exclude.mapTo(HashSet(), aliases::resolveKey),
    )
}

/** The stored tag filter, read by both libraries' filters and by everything that edits it. */
fun ReikaiLibraryPreferences.tagFilterFlow(): Flow<TagFilter> = combine(
    filterTagsInclude.changes(),
    filterTagsExclude.changes(),
    filterTagsIncludeAll.changes(),
    filterTagsExcludeAll.changes(),
    filterNoTags.changes(),
    ::TagFilter,
)

/** The stored tag filter as it is now, for a reader that cannot wait on [tagFilterFlow]. */
fun ReikaiLibraryPreferences.currentTagFilter() = TagFilter(
    filterTagsInclude.get(),
    filterTagsExclude.get(),
    filterTagsIncludeAll.get(),
    filterTagsExcludeAll.get(),
    filterNoTags.get(),
)

/** A tag filter kept under a [name], which the picker applies with one tap. */
@Serializable
data class SavedTagFilter(val name: String, val filter: TagFilter)

/** Saves the current tag filter as [name], replacing a saved one of that name in its place. */
fun ReikaiLibraryPreferences.saveTagFilter(name: String) {
    val saved = SavedTagFilter(name.trim(), currentTagFilter())
    val list = savedTagFilters.get()
    val at = list.indexOfFirst { it.name == saved.name }
    savedTagFilters.set(if (at < 0) list + saved else list.toMutableList().apply { set(at, saved) })
}

fun ReikaiLibraryPreferences.deleteSavedTagFilter(name: String) {
    savedTagFilters.set(savedTagFilters.get().filterNot { it.name == name })
}

fun ReikaiLibraryPreferences.applyTagFilter(filter: TagFilter) {
    filterTagsInclude.set(filter.include)
    filterTagsExclude.set(filter.exclude)
    filterTagsIncludeAll.set(filter.includeAll)
    filterTagsExcludeAll.set(filter.excludeAll)
    filterNoTags.set(filter.noTags)
}

/** One tag's three states in the picker, which a tap cycles through: not filtered, required, then hidden. */
fun ReikaiLibraryPreferences.cycleTag(key: String) = editTags(key) { tag, include, exclude ->
    when (tag) {
        in include -> include - tag to exclude + tag
        in exclude -> include to exclude - tag
        else -> include + tag to exclude
    }
}

/** Shows only series carrying [key], replacing the other required tags. */
fun ReikaiLibraryPreferences.showOnlyTag(key: String) {
    editTags(key) { tag, _, exclude -> setOf(tag) to exclude - tag }
    // Only untagged series would leave nothing to show.
    if (filterNoTags.get() == TriState.ENABLED_IS) filterNoTags.set(TriState.DISABLED)
}

fun ReikaiLibraryPreferences.hideTag(key: String) =
    editTags(key) { tag, include, exclude -> include - tag to exclude + tag }

fun ReikaiLibraryPreferences.clearTag(key: String) =
    editTags(key) { tag, include, exclude -> include - tag to exclude - tag }

/**
 * Writes the filter's tags as [edit] makes them from tag [key], edited as the library reads them, so a tap on
 * an alias's target cycles a tag stored under the alias. The sets keep what the user picked: an untouched tag
 * keeps its stored name and [key] is stored as tapped, so removing the alias gives the old tag back.
 */
private fun ReikaiLibraryPreferences.editTags(
    key: String,
    edit: (tag: String, include: Set<String>, exclude: Set<String>) -> Pair<Set<String>, Set<String>>,
) {
    val aliases = currentTagAliases()
    val tag = aliases.resolveKey(key)
    val stored = currentTagFilter()
    val read = stored.through(aliases)
    val (include, exclude) = edit(tag, read.include, read.exclude)
    // An edit only ever adds the tapped tag, so a read tag no stored one gives is that one.
    fun Set<String>.storedAs(edited: Set<String>): Set<String> {
        val kept = filterTo(HashSet()) { aliases.resolveKey(it) in edited }
        if (tag in edited && kept.none { aliases.resolveKey(it) == tag }) kept += key
        return kept
    }
    filterTagsInclude.set(stored.include.storedAs(include))
    filterTagsExclude.set(stored.exclude.storedAs(exclude))
}

fun ReikaiLibraryPreferences.clearTagFilter() {
    filterTagsInclude.set(emptySet())
    filterTagsExclude.set(emptySet())
    filterNoTags.set(TriState.DISABLED)
}

/** A series' tags as [TagFilter.matchesKeys] reads them, blank ones dropped. */
fun tagKeys(tags: Collection<String>): Set<String> = tags.mapNotNullTo(HashSet()) { tagKey(it).ifEmpty { null } }

/**
 * A tag as the library compares it: case, and runs of dashes, underscores and ASCII whitespace, folded to
 * one space. Walked by hand, since every filter, search and grouping pass keys each row's tags.
 */
fun tagKey(tag: String): String {
    val key = StringBuilder(tag.length)
    var separated = false
    for (char in tag.lowercase()) {
        if (char in TAG_SEPARATORS) {
            separated = key.isNotEmpty()
        } else {
            if (separated) key.append(' ')
            separated = false
            key.append(char)
        }
    }
    return key.toString().trim()
}

private const val TAG_SEPARATORS = "-_ \t\n\u000B\u000C\r"

/**
 * A tag as every library label shows it, in title case: "slice of life" as "Slice of Life", a source's
 * ALL CAPS "ACTION" as "Action". A minor word after the first stays lower case, and a short ALL CAPS
 * word is taken for an acronym (BL, GL) and kept. Matching never reads this; it reads [tagKey].
 */
fun tagLabel(tag: String): String = tag.trim().split(' ').withIndex().joinToString(" ") { (index, word) ->
    val isAllCaps = word.any(Char::isLetter) && word == word.uppercase()
    val lower = word.lowercase()
    when {
        isAllCaps && word.length <= 3 && lower !in MINOR_WORDS -> word
        index > 0 && lower in MINOR_WORDS -> lower
        else -> (if (isAllCaps) lower else word).replaceFirstChar(::keySafeUppercase)
    }
}

// An alias stores a label and keys it again, so a first letter whose capital lower-cases elsewhere (ı, I, i) stays.
private fun keySafeUppercase(char: Char): Char = char.uppercaseChar().takeIf { it.lowercaseChar() == char } ?: char

private val MINOR_WORDS = setOf(
    "a", "an", "and", "as", "at", "but", "by", "for", "in", "nor", "of", "on", "or", "per", "the", "to", "vs", "via",
)

/**
 * One of a series' tags as a screen shows it: its [label], and the source's own [spelling] behind it. [shown] is what
 * is written on it, the label translated on a details page, as the library filters by the label.
 */
data class LabelledTag(val label: String, val spelling: String, val shown: String = label)

/**
 * A series' [tags] as every screen shows them, for both content types: read through the [aliases], blank ones
 * dropped, each [tagKey] once under its first tag. The [LabelledTag.spelling] is what that source sent, which a
 * search of the source and a copy take, since a source only knows its own names.
 */
fun labelledTags(tags: List<String>, aliases: TagAliases): List<LabelledTag> {
    val seen = HashSet<String>()
    return tags.mapNotNull { tag ->
        val resolved = aliases.resolve(tag)
        val key = tagKey(resolved)
        if (key.isEmpty() || !seen.add(key)) null else LabelledTag(tagLabel(resolved), tag)
    }
}

/** One tag the picker offers: its [key], the first spelling the library shows it in, and how many series carry it. */
data class TagChoice(val key: String, val label: String, val count: Int)

/** Every tag across [series] (each one series' tags), most common first, then by name. */
fun tagChoices(series: List<Collection<String>>): List<TagChoice> {
    val labels = LinkedHashMap<String, String>()
    val counts = HashMap<String, Int>()
    series.forEach { tags ->
        tags.mapNotNullTo(HashSet()) { tag ->
            tagKey(tag).ifEmpty { null }?.also { labels.putIfAbsent(it, tagLabel(tag)) }
        }.forEach { counts[it] = (counts[it] ?: 0) + 1 }
    }
    return labels.map { (key, label) -> TagChoice(key, label, counts.getValue(key)) }
        .sortedWith(compareByDescending<TagChoice> { it.count }.thenBy { it.label.lowercase() })
}
