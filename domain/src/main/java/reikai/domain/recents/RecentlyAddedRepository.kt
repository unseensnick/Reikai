package reikai.domain.recents

import kotlinx.coroutines.flow.Flow
import kotlin.time.Instant

/**
 * The recents surface's newly-added lane, which has no upstream twin on either content type, so it is
 * Reikai-owned end to end rather than a patch on Mihon's manga repository. Both feeds carry the same
 * category filter as the other lanes; empty id lists mean no constraint. [after] bounds the lane the
 * way the updated lane is bounded, and [limit] caps it, because nothing bounds a library naturally.
 * A series hidden from the library is left out, and with [seriesMerging] on so is a merged one with a hidden member.
 */
interface RecentlyAddedRepository {
    fun subscribeManga(
        after: Instant,
        limit: Long,
        includedCategories: List<Long>,
        excludedCategories: List<Long>,
        seriesMerging: Boolean,
    ): Flow<List<RecentlyAddedManga>>

    fun subscribeNovels(
        after: Instant,
        limit: Long,
        includedCategories: List<Long>,
        excludedCategories: List<Long>,
        seriesMerging: Boolean,
    ): Flow<List<RecentlyAddedNovel>>
}
