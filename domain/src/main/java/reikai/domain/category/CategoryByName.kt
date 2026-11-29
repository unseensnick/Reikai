package reikai.domain.category

import tachiyomi.domain.category.model.Category

/**
 * Among categories sharing one name, the one of [contentType], else any of them. A name can belong to a
 * universal row and a typed one at once, and a restore binds by name, so it has to pick deterministically.
 */
fun List<Category>.preferring(contentType: Long): Category? =
    firstOrNull { it.contentType == contentType } ?: firstOrNull()

/** A backed-up category as a restore matches it: its name and the content type the backup recorded. */
class BackedUpCategory(val name: String, val contentType: Long)

/**
 * The row here a backed-up category means, among this device's rows grouped by name: one of its name, of
 * the type the backup recorded first, so a universal category lands in the universal row even beside a
 * same-named typed one.
 */
fun Map<String, List<Category>>.rowFor(category: BackedUpCategory): Category? =
    this[category.name]?.preferring(category.contentType)
