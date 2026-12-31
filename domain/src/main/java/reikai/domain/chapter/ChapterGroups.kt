package reikai.domain.chapter

/** Older sources and backups have one opaque credit. Commas can be part of a group's name. */
fun chapterGroups(groups: List<String>, legacy: String?): List<String> {
    if (groups.isEmpty()) return listOfNotNull(legacy?.trim()?.ifEmpty { null })
    return groups.mapNotNull { it.trim().ifEmpty { null } }.distinct()
}

/**
 * A chapter language as the hidden groups hold it, beside the group names: hiding one takes the same road to badges,
 * Updates, merged lists, downloads and backups. The exclusion views spell the prefix too.
 */
const val HIDDEN_LANGUAGE_PREFIX = "lang:"

/** The language a hidden-groups entry stands for, null for a group's name. */
fun hiddenLanguage(entry: String): String? =
    entry.takeIf { it.startsWith(HIDDEN_LANGUAGE_PREFIX) }?.removePrefix(HIDDEN_LANGUAGE_PREFIX)

/** Whether [entries], the groups and languages a list has, offer a choice of language. */
fun offersLanguages(entries: Set<String>): Boolean = entries.count { hiddenLanguage(it) != null } > 1

/** Match the SQL exclusion views, including the unnamed group key. A hidden [language] hides every group's chapters. */
fun groupsExcluded(groups: List<String>, language: String?, excluded: Set<String>): Boolean =
    (language != null && HIDDEN_LANGUAGE_PREFIX + language in excluded) ||
        if (groups.isEmpty()) "" in excluded else groups.all { it in excluded }
