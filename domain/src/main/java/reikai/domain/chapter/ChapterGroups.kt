package reikai.domain.chapter

/** Older sources and backups have one opaque credit. Commas can be part of a group's name. */
fun chapterGroups(groups: List<String>, legacy: String?): List<String> {
    if (groups.isEmpty()) return listOfNotNull(legacy?.trim()?.ifEmpty { null })
    return groups.mapNotNull { it.trim().ifEmpty { null } }.distinct()
}

/** Match the SQL exclusion views, including the unnamed group key. */
fun groupsExcluded(groups: List<String>, excluded: Set<String>): Boolean =
    if (groups.isEmpty()) "" in excluded else groups.all { it in excluded }
