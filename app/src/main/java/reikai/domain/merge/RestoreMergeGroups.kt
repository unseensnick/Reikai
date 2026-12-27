package reikai.domain.merge

import dev.zacsweers.metro.Inject
import reikai.domain.db.Transactions
import reikai.domain.library.ContentType
import reikai.domain.manga.MangaMergeManager
import reikai.domain.novel.NovelMergeManager

/**
 * Materialise backed-up merge groups against the library as it stands, in one pass, resolved against
 * ONE snapshot of local membership so the result cannot depend on write order.
 *
 * The backup is authoritative for the entries it names; local members it does not name keep their own
 * group while two or more remain. Order and the ranking flag come from the surviving local group, except
 * for another app's merges, which arrive ranked. Rules: docs/dev/subsystems/merged-series.md.
 */
@Inject
class RestoreMergeGroups(
    private val repository: MergeGroupRepository,
    private val transactions: Transactions,
    private val mangaMergeManager: MangaMergeManager,
    private val novelMergeManager: NovelMergeManager,
) {

    /**
     * Restore a backup's groups from their refs, each resolved to a local id through [resolve]. [prefEra]
     * is null for a backup that stores every group; a 0.3.x one never wrote its same-title groups, so
     * they are rebuilt here by the upgrade migration's rule. [ranked] groups are another app's merges.
     */
    suspend fun <R> fromBackup(
        contentType: ContentType,
        groups: List<List<R>>,
        prefEra: PrefEraGrouping<R>?,
        ranked: List<List<R>> = emptyList(),
        resolve: suspend (R) -> Long?,
    ) {
        val manual = groups.map { refs -> refs.mapNotNull { resolve(it) } }
        val rankedIds = ranked.map { refs -> refs.mapNotNull { resolve(it) } }
        if (prefEra == null) return invoke(contentType, manual, rankedIds)
        val candidates = prefEra.favorites.mapNotNull { favorite ->
            resolve(favorite.ref)?.let { MergeGroupReconstruction.Candidate(it, favorite.title, favorite.author) }
        }
        val unmerges = prefEra.unmerges.map { refs -> refs.mapNotNull { resolve(it) } }
        invoke(
            contentType,
            MergeGroupReconstruction.reconstruct(candidates, manual, unmerges, prefEra.switches),
            rankedIds,
        )
    }

    /**
     * [groups] is one list of already-resolved local ids per backed-up group, in ref order. Groups
     * with fewer than two resolvable members are dropped by the caller or here; either way they
     * cannot form a group. A [ranked] group keeps its own order as the user's, and claims its members
     * before [groups] do, so a same-title group rebuilt beside it cannot split it.
     */
    suspend operator fun invoke(
        contentType: ContentType,
        groups: List<List<Long>>,
        ranked: List<List<Long>> = emptyList(),
    ) {
        val tagged = ranked.map { it to true } + groups.map { it to false }
        if (tagged.isEmpty()) return
        val memberships = repository.getAllMemberships(contentType)

        // First backup group to name an entry keeps it: an entry can only be in one group, and
        // deciding that here rather than letting the writes fight means the result does not depend
        // on which order they happen to run in.
        val claimed = HashSet<Long>()
        val restored = tagged.mapNotNull { (group, isRanked) ->
            val ids = group.distinct().filterNot { it in claimed }
            ids.takeIf { it.size >= 2 }?.also { claimed += it }?.let { it to isRanked }
        }
        if (restored.isEmpty()) return

        // What the local groups losing members will be left with, read BEFORE anything is written:
        // these members are not part of the restore, so their grouping should survive it.
        val remainders = memberships
            .filterKeys { it in claimed }
            .values.distinct()
            .mapNotNull { groupId ->
                val members = repository.getMembers(contentType, groupId)
                val keep = members.filterNot { it in claimed }
                keep.takeIf { it.size >= 2 }?.let {
                    // A remainder whose leading source the restore just took away is no longer the order
                    // the user set, so presenting it as theirs would move the library cover and the details
                    // trunk onto a source they never put in front.
                    it to carriesRanking(groupId, members, it.toHashSet())
                }
            }

        // A group whose members do not all go to one restored group breaks up, so each member needs its own copy of
        // the tracker binding the group shares, as on every other split.
        val goesTo = restored.flatMapIndexed { index, (ids, _) -> ids.map { it to index } }.toMap()
        val splitting = memberships.entries.groupBy({ it.value }, { it.key }).values
            .filter { members -> members.any { it in claimed } && members.distinctBy { goesTo[it] }.size > 1 }
            .map { it.first() }

        // Resolved BEFORE anything is written, like the remainders above: the first write deletes the
        // very group rows the rest would read their order and flag from.
        val plans = restored.map { (ids, isRanked) ->
            if (isRanked) return@map ids to true
            val localGroupId = ids.firstNotNullOfOrNull { memberships[it] }
            val localOrder = localGroupId?.let { repository.getMembers(contentType, it) }.orEmpty()
            val local = localOrder.toHashSet()
            val named = ids.toHashSet()
            val ordered = localOrder.filter { it in named } + ids.filterNot { it in local }
            // A backup group can span two local groups, taking some members from a ranked one and leaving its
            // trunk behind; carrying the flag there would present an order nobody chose as the user's own.
            ordered to carriesRanking(localGroupId, localOrder, named)
        }

        // One transaction for the whole plan. Each materialize deletes its members' existing groups
        // before rebuilding, and the remainders that put untouched local members back run last, so a
        // restore stopped part way must leave every group as it was.
        transactions.runThrowingOnRollback {
            if (splitting.isNotEmpty()) mergeManagerOf(contentType).handOutTrackersBeforeRemoval(splitting)
            plans.forEach { (ids, override) ->
                val _ = repository.materializeGroup(contentType, ids, overrideSourceRanking = override)
            }
            remainders.forEach { (ids, override) ->
                val _ = repository.materializeGroup(contentType, ids, overrideSourceRanking = override)
            }
        }
    }

    private fun mergeManagerOf(contentType: ContentType): EntryMergeManager =
        if (contentType == ContentType.NOVELS) novelMergeManager else mangaMergeManager

    /**
     * Whether group [groupId], in [order], keeps its source ranking once only [kept] of it remains: while its
     * first member, the source the user put in front, is still there and the group was ranked.
     */
    private suspend fun carriesRanking(groupId: Long?, order: List<Long>, kept: Set<Long>): Boolean =
        order.firstOrNull()?.let { it in kept } == true &&
            groupId?.let { repository.getGroup(it)?.overrideSourceRanking } == true
}

/**
 * What a backup without the stored-groups marker (Reikai 0.3.x, which derived same-title groups live)
 * says about grouping beyond its manual merges: its favourites, its unmerge pairs and its own switches.
 */
class PrefEraGrouping<R>(
    val favorites: List<Favorite<R>>,
    val unmerges: List<List<R>>,
    val switches: MergeGroupReconstruction.TitleSwitches,
) {
    class Favorite<R>(val ref: R, val title: String, val author: String?)
}
