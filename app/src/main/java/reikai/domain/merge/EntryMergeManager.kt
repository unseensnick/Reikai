package reikai.domain.merge

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import reikai.domain.library.ContentType
import reikai.domain.library.ReikaiLibraryPreferences
import tachiyomi.core.common.preference.Preference

/**
 * Source-grouping operations for one content type, backed by [MergeGroupRepository]. One class serves
 * both, with the type fixed at construction by the thin [reikai.domain.manga.MangaMergeManager] /
 * [reikai.domain.novel.NovelMergeManager] subclasses. [ReikaiLibraryPreferences.seriesMergingEnabled]
 * gates resolution: off resolves every entry standalone, preserving groups. [onBeforeDissolve] runs
 * on every path that breaks a group up, since a merged group shares one tracker binding whose copies
 * must be handed out at that moment; it lives here, not at call sites, three of which forgot it.
 */
open class EntryMergeManager(
    private val contentType: ContentType,
    private val repository: MergeGroupRepository,
    private val preferences: ReikaiLibraryPreferences,
    // The type's own "suggest grouping same-title series" switch, which each subclass hands in.
    private val sameTitlePreference: Preference<Boolean>,
    // Runs after a merge with the group's library members in order, so the members joining take the
    // settings owner's chapter settings, reader flags and categories (GroupKeptSettings.adoptOwner).
    private val onMerged: suspend (memberIds: List<Long>) -> Unit,
    private val onBeforeDissolve: suspend (memberIds: List<Long>) -> Unit,
) : MergeManager {

    /**
     * The group [targetId] belongs to, or just itself when ungrouped, merging is off, or it has left
     * the library. Library members only: a removed entry keeps its group so a re-add rejoins it, but
     * stops feeding what the group shows, and opened from History or Browse it resolves on its own.
     * Every display and aggregation read resolves through here; data operations read
     * [MergeGroupRepository.getMembers] instead. See docs/dev/subsystems/merged-series.md "The group".
     */
    suspend fun computeRelatedIds(targetId: Long): LongArray =
        resolveRelated(listOf(targetId)) { favoriteMembersOf(it) }.getValue(targetId).toLongArray()

    /** The library members of [targetId]'s group in order, whether or not [targetId] is one; just
     *  [targetId] when it is ungrouped or merging is off. What an entry outside the library would rejoin. */
    suspend fun groupLibraryMembers(targetId: Long): List<Long> {
        if (!preferences.seriesMergingEnabled.get()) return listOf(targetId)
        return favoriteMembersOf(targetId) ?: listOf(targetId)
    }

    /** The library members of [id]'s group in order, null when it is ungrouped; ignores the merging switch. */
    private suspend fun favoriteMembersOf(id: Long): List<Long>? =
        repository.getGroupId(contentType, id)?.let { repository.getFavoriteMembers(contentType, it) }

    /** [computeRelatedIds] for each of [ids], from one membership read plus one per group they reach. */
    suspend fun relatedIdsOf(ids: List<Long>): Map<Long, List<Long>> {
        var memberships: Map<Long, Long>? = null
        val groups = HashMap<Long, List<Long>>()
        return resolveRelated(ids) { id ->
            val all = memberships ?: repository.getAllMemberships(contentType).also { memberships = it }
            all[id]?.let { groupId -> groups.getOrPut(groupId) { repository.getFavoriteMembers(contentType, groupId) } }
        }
    }

    /** The one resolution rule behind [computeRelatedIds] and [relatedIdsOf], which differ only in how they read
     *  a group's library members ([groupMembersOf], null when ungrouped); unread while merging is off. */
    private suspend inline fun resolveRelated(
        ids: List<Long>,
        groupMembersOf: (Long) -> List<Long>?,
    ): Map<Long, List<Long>> {
        if (!preferences.seriesMergingEnabled.get()) return ids.associateWith { listOf(it) }
        return ids.associateWith { id -> groupMembersOf(id)?.takeIf { id in it } ?: listOf(id) }
    }

    /** Every group's library members, each in order; empty while merging is off, as [groupLibraryMembers] is. */
    suspend fun libraryGroups(): List<List<Long>> {
        if (!preferences.seriesMergingEnabled.get()) return emptyList()
        return repository.getAllMemberships(contentType).values.distinct()
            .map { repository.getFavoriteMembers(contentType, it) }
    }

    /**
     * Emits whenever [computeRelatedIds] could answer differently, first on collection: a library
     * member joining or leaving a group, or the merging switch flipping. A removed entry keeps its
     * membership row, so [membershipChanges] misses a re-add or a removal. What a screen holding a
     * resolved group re-resolves on.
     */
    fun relatedIdsChanges(): Flow<Unit> {
        val libraryMemberships = repository.getLibraryMembershipsAsFlow(contentType)
        return combine(libraryMemberships, preferences.seriesMergingEnabled.changes()) { memberships, enabled ->
            memberships to enabled
        }
            .distinctUntilChanged()
            .map { }
    }

    /** [computeRelatedIds] as a `List`, for the tracking interactors of both types. */
    suspend fun relatedIdsList(targetId: Long): List<Long> = computeRelatedIds(targetId).toList()

    /** The group [targetId] is in, or null when it is in none or grouping is switched off. What a
     *  caller reading the group's stored stitch needs, since that is keyed by group rather than entry. */
    suspend fun groupIdOf(targetId: Long): Long? =
        if (preferences.seriesMergingEnabled.get()) repository.getGroupId(contentType, targetId) else null

    /**
     * Fold [ids] into one group. Refused while merging is off: nothing renders the group, and the
     * library's Unmerge only appears for a row the collapse marked, so the write had no undo.
     *
     * Only this verb is gated. Maintaining a group that exists (replace, remove, dissolve, reorder,
     * restore) stays live, because the switch hides grouping rather than discarding it.
     */
    override suspend fun merge(ids: List<Long>) {
        if (!preferences.seriesMergingEnabled.get()) return
        val groupId = repository.merge(contentType, ids) ?: return
        onMerged(repository.getFavoriteMembers(contentType, groupId))
    }

    /**
     * Atomically swap [oldId] out of its group and [newId] in (a replace migration); no-op when
     * [oldId] is ungrouped.
     *
     * Usually only membership changes, but migrating onto a sibling of the same group leaves the
     * target alone and really does break the group up, so the hook is handed to the repository. It
     * has to run inside that transaction, while the departing entry is still favorited.
     */
    suspend fun replaceInGroup(oldId: Long, newId: Long) {
        repository.replaceInGroup(contentType, oldId, newId, onBeforeDissolve)
    }

    /**
     * Gives [migratedId]'s whole group one set of the settings a merged series keeps once, once it has taken over from
     * a series that showed [ownerId]'s: that member's while it is in the group, else the ones [migratedId] took over.
     */
    suspend fun alignGroup(migratedId: Long, ownerId: Long) {
        val members = groupLibraryMembers(migratedId)
        val from = ownerId.takeIf { it in members } ?: migratedId
        if (members.size > 1) onMerged(listOf(from) + (members - from))
    }

    /**
     * What an exact undo of a split needs, read before the split runs: a group that shrinks below two
     * members is deleted outright and takes its ranking with it, so the flag cannot be recovered
     * afterwards. Empty for an ungrouped entry.
     */
    override suspend fun captureGroup(anchorId: Long): GroupSnapshot {
        val groupId = repository.getGroupId(contentType, anchorId) ?: return GroupSnapshot.EMPTY
        return GroupSnapshot(
            orderedMemberIds = repository.getMembers(contentType, groupId),
            overrideSourceRanking = repository.getGroup(groupId)?.overrideSourceRanking == true,
        )
    }

    /** Put a captured group back exactly: same members, same order, same ranking. */
    override suspend fun restoreGroup(snapshot: GroupSnapshot) {
        val _ = repository.materializeGroup(contentType, snapshot.orderedMemberIds, snapshot.overrideSourceRanking)
    }

    override fun membershipChanges(): Flow<Map<Long, Long>> =
        repository.getLibraryMembershipsAsFlow(contentType)

    /**
     * Split [targetIds] out of their group, keeping the survivors grouped; the group is dissolved when
     * fewer than two members remain (the "remove all sources" case). The tracker hand-out reads the
     * group's library members as stored now, not as a screen last resolved them.
     */
    override suspend fun removeFromGroup(targetIds: List<Long>) {
        val groupId = targetIds.firstNotNullOfOrNull { repository.getGroupId(contentType, it) } ?: return
        onBeforeDissolve(repository.getFavoriteMembers(contentType, groupId))
        val _ = repository.removeFromGroup(contentType, targetIds)
    }

    /**
     * Whether the add-time duplicate dialog offers grouping (the picker and the "add to existing group"
     * action). Needs the same-title suggestion pref and the master switch: with grouping switched off
     * every series resolves standalone, so offering to group would build a group nothing displays.
     */
    val suggestGroupingOnAdd: Boolean
        get() = preferences.seriesMergingEnabled.get() && sameTitlePreference.get()

    /**
     * Group id per id in [ids] for callers rendering group-collapsed cards (the add-time duplicate
     * dialog). Ungrouped ids are absent. One batch query rather than a read per id. Empty when merging is
     * disabled, so nothing collapses while groups are hidden, matching every other resolution path.
     */
    suspend fun groupIdsFor(ids: List<Long>): Map<Long, Long> {
        val memberships = memberships()
        return ids.mapNotNull { id -> memberships[id]?.let { id to it } }.toMap()
    }

    /** Entry id to group id for every grouped entry; empty while merging is off, so nothing collapses. */
    suspend fun memberships(): Map<Long, Long> =
        if (preferences.seriesMergingEnabled.get()) repository.getAllMemberships(contentType) else emptyMap()

    /**
     * [items] in the buckets a surface counting merged series once reads (Stats, the library export):
     * a group's members together, ordered by id so its lowest-id member leads whatever the caller's
     * sort. Grouped only while merging is on, since [groupIdsFor] is empty otherwise.
     */
    private suspend fun <T> seriesBuckets(items: List<T>, id: (T) -> Long): List<MergeBucket<T>> {
        val sorted = items.distinctBy(id).sortedBy(id)
        return sorted.bucketByMergeGroup(groupIdsFor(sorted.map(id)), mergingEnabled = true, id)
    }

    /**
     * [seriesBuckets] with each merged group's members in [rank]'s order, the library lead first, so a
     * surface reading a series off its first member reads the one its library row shows. [rank] gets the
     * members and the group's override order, read once for every group from the query the library
     * collapse reads ([MergeGroupRepository.getOverrideRankingsAsFlow]).
     */
    suspend fun <T> rankedSeriesBuckets(
        items: List<T>,
        id: (T) -> Long,
        rank: (members: List<T>, memberRanking: List<Long>) -> List<T>,
    ): List<MergeBucket<T>> {
        val buckets = seriesBuckets(items, id)
        if (buckets.all { it.groupId == null }) return buckets
        val overrides = repository.getOverrideRankingsAsFlow(contentType).first()
        return buckets.map { bucket ->
            val groupId = bucket.groupId ?: return@map bucket
            MergeBucket(groupId, rank(bucket.members, overrides[groupId].orEmpty()))
        }
    }

    /**
     * The group of [anchorId] in its own priority order when the group overrides the global source
     * ranking, else empty (aggregation then falls back to the global list). This is the per-group
     * override channel: aggregation ranks members by this order directly, so two members sharing a
     * source still order distinctly (a source-id list could not tell them apart).
     */
    suspend fun overrideRankingMemberIds(anchorId: Long): List<Long> {
        val groupId = repository.getGroupId(contentType, anchorId) ?: return emptyList()
        if (repository.getGroup(groupId)?.overrideSourceRanking != true) return emptyList()
        return repository.getMembers(contentType, groupId)
    }

    /** Persist [orderedMemberIds] as the group's source order (0 = trunk) and turn the override on. The
     *  ids are the manage-sources rows after a drag; the group is resolved from the first of them. */
    override suspend fun setSourceOrder(orderedMemberIds: List<Long>) {
        val groupId = orderedMemberIds.firstNotNullOfOrNull { repository.getGroupId(contentType, it) } ?: return
        repository.setSourceOrder(contentType, groupId, orderedMemberIds)
    }

    /** Clear the per-group override for [anchorId]'s group (back to the global ranking). */
    override suspend fun clearSourceOrder(anchorId: Long) {
        val groupId = repository.getGroupId(contentType, anchorId) ?: return
        repository.clearSourceOrder(contentType, groupId)
    }

    /**
     * Hand each member of [entryIds]' groups its own copy of the shared tracker binding, for entries
     * about to leave the library while their group stays.
     *
     * Must run BEFORE the unfavorite: the hand-out skips non-favorites, so afterwards the leaving
     * entry is precisely who it misses. Runs with merging off too, as every dissolve path does: the
     * switch hides a group but keeps its one shared binding, which a member leaving would take with it.
     */
    suspend fun handOutTrackersBeforeRemoval(entryIds: List<Long>) {
        val groupIds = repository.getAllMemberships(contentType)
        entryIds.mapNotNullTo(LinkedHashSet()) { groupIds[it] }.forEach { groupId ->
            onBeforeDissolve(repository.getFavoriteMembers(contentType, groupId))
        }
    }

    /** Fully dissolve the group of each of [targetIds] (the library bulk "Unmerge"). Ungrouped targets
     *  are skipped. The hand-out reads the stored group, not [computeRelatedIds], so the switch is ignored. */
    suspend fun unmerge(targetIds: List<Long>) {
        targetIds.distinct().forEach { targetId ->
            val members = favoriteMembersOf(targetId) ?: return@forEach
            onBeforeDissolve(members)
            repository.dissolve(contentType, targetId)
        }
    }

    /** Dissolve every group of this content type (the Settings "Clear all merges" action). */
    suspend fun clearAllMergesIncludingAuto() {
        repository.getAllMemberships(contentType)
            .entries.groupBy({ it.value }, { it.key })
            .values.forEach { members -> onBeforeDissolve(members) }
        repository.clearAll(contentType)
    }
}
