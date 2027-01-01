package reikai.data.backup

import eu.kanade.tachiyomi.data.backup.models.BackupCategory
import eu.kanade.tachiyomi.data.backup.models.BackupManualOrderFields
import eu.kanade.tachiyomi.data.backup.models.BackupManualPosition
import eu.kanade.tachiyomi.data.backup.models.BackupNovelCategory
import reikai.domain.category.BackedUpCategory
import reikai.domain.category.CategoryContentType.NOVEL
import reikai.domain.category.CategoryContentType.UNIVERSAL
import reikai.domain.category.preferring
import reikai.domain.category.rowFor
import reikai.domain.library.ContentType
import reikai.domain.library.LibraryManualOrderRepository
import tachiyomi.domain.category.model.Category
import tachiyomi.domain.category.repository.CategoryRepository

/** The Default category's order, the system row's own, which a backup never lists among its categories. */
private const val DEFAULT_CATEGORY_ORDER = -1L

/**
 * The categories step both content types share: each series' categories by order, from [byEntry], set
 * through [setOrders], and its places in Manual orders, which name those same categories.
 */
suspend fun <E, B : BackupManualOrderFields> List<Pair<E, B>>.writeCategories(
    contentType: ContentType,
    idOf: (E) -> Long,
    byEntry: Map<Long, List<Category>>,
    setOrders: B.(List<Long>) -> Unit,
    manualOrder: LibraryManualOrderRepository,
    categories: CategoryRepository,
) {
    writeRows(byEntry, idOf) { _, backup, rows -> backup.setOrders(rows.map { it.order }) }
    writeManualOrder(contentType, idOf, manualOrder, categories)
}

/**
 * Writes each entry's places in Manual orders onto its backup, both content types alike: a place names its
 * category by order, as the entry's categories do, since category ids differ between devices.
 */
suspend fun <E, B : BackupManualOrderFields> List<Pair<E, B>>.writeManualOrder(
    contentType: ContentType,
    idOf: (E) -> Long,
    manualOrder: LibraryManualOrderRepository,
    categories: CategoryRepository,
) {
    val places = manualOrder.getForEntries(contentType, map { idOf(it.first) }).groupBy { it.entryId }
    if (places.isEmpty()) return
    val orderOf = categories.getUnfiltered().associate { it.id to it.order }
    // Counted from zero, as [LibraryManualOrderRepository.yieldToRestore] needs: one restore leaves the places that
    // were here before it below zero, and written as they are they would sort among another device's own
    val lowest = manualOrder.lowestPositions()
    forEach { (entry, backup) ->
        backup.manualOrder = places[idOf(entry)].orEmpty().mapNotNull { place ->
            orderOf[place.categoryId]?.let {
                BackupManualPosition(
                    it,
                    place.position - minOf(lowest[place.categoryId] ?: 0L, 0L),
                )
            }
        }
    }
}

/**
 * A backup entry's places as this device's (category id, position) pairs: Default by its fixed order, any
 * other category through [categoryIdOf], which maps a backup order to a device category by name.
 */
fun BackupManualOrderFields.restoredManualOrder(categoryIdOf: (order: Long) -> Long?): List<Pair<Long, Long>> =
    manualOrder.mapNotNull { place ->
        val categoryId = if (place.categoryOrder == DEFAULT_CATEGORY_ORDER) {
            Category.UNCATEGORIZED_ID
        } else {
            categoryIdOf(place.categoryOrder)
        }
        categoryId?.let { it to place.position }
    }

/**
 * A backup's category orders as this device's category ids, both content types alike: an order names a
 * backed-up category in [byOrder], then its row here by [rowFor].
 */
fun backupCategoryIds(byOrder: Map<Long, BackedUpCategory>, device: List<Category>): (order: Long) -> Long? {
    val byName = device.groupBy { it.name }
    return { order -> byOrder[order]?.let { byName.rowFor(it)?.id } }
}

/** The backup's manga categories by order, each with the content type it recorded. */
fun List<BackupCategory>.backedUpByOrder(): Map<Long, BackedUpCategory> =
    associate { it.order to BackedUpCategory(it.name, it.contentType) }

/**
 * The backup's novel categories by order. Their own message records no content type, so one the manga list
 * records as universal at the same order (one table numbers both) is universal, and the rest are novels'.
 */
fun List<BackupNovelCategory>.backedUpByOrder(universalOrders: Set<Long>): Map<Long, BackedUpCategory> =
    associate { it.order to BackedUpCategory(it.name, if (it.order in universalOrders) UNIVERSAL else NOVEL) }

/** The orders of the backup's universal categories, which its novel list holds too. */
fun List<BackupCategory>.universalOrders(): Set<Long> =
    filter { it.contentType == UNIVERSAL }.mapTo(HashSet()) { it.order }

/** The sort a backed-up Manual category started from, with the name and type its restore matches it by. */
class BackedUpManualBase(val name: String, val contentType: Long, val base: Long)

/**
 * Gives each category a restore created the sort its Manual order started from, as its flags came over too.
 * [device] is read only when one of them carries a base.
 */
suspend fun LibraryManualOrderRepository.restoreBases(
    created: List<BackedUpManualBase>,
    device: suspend () -> List<Category>,
) {
    if (created.isEmpty()) return
    val byName = device().groupBy { it.name }
    created.forEach { backup ->
        byName[backup.name].orEmpty().preferring(backup.contentType)?.let { setBase(it.id, backup.base) }
    }
}
