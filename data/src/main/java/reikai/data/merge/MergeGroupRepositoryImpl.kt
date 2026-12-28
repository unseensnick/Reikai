package reikai.data.merge

import app.cash.sqldelight.async.coroutines.awaitAsList
import app.cash.sqldelight.async.coroutines.awaitAsOne
import app.cash.sqldelight.async.coroutines.awaitAsOneOrNull
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import reikai.data.toDbValue
import reikai.domain.library.ContentType
import reikai.domain.merge.MergeGroupRepository
import reikai.domain.merge.RankedMember
import reikai.domain.merge.model.MemberCover
import reikai.domain.merge.model.MergeGroup
import tachiyomi.data.Database
import tachiyomi.data.subscribeToList

@Inject
@SingleIn(AppScope::class)
@ContributesBinding(AppScope::class)
class MergeGroupRepositoryImpl(
    private val database: Database,
) : MergeGroupRepository {

    private val queries = database.merge_groupQueries

    override suspend fun getGroup(groupId: Long): MergeGroup? =
        queries.getGroup(groupId).awaitAsOneOrNull()?.let(::mapGroup)

    override suspend fun getGroupId(contentType: ContentType, entryId: Long): Long? =
        when (contentType) {
            ContentType.MANGA -> queries.mangaGroupId(entryId).awaitAsOneOrNull()
            ContentType.NOVELS -> queries.novelGroupId(entryId).awaitAsOneOrNull()
            ContentType.ALL -> error(ALL_UNSUPPORTED)
        }

    override suspend fun getMembers(contentType: ContentType, groupId: Long): List<Long> =
        when (contentType) {
            ContentType.MANGA -> queries.mangaMembers(groupId).awaitAsList()
            ContentType.NOVELS -> queries.novelMembers(groupId).awaitAsList()
            ContentType.ALL -> error(ALL_UNSUPPORTED)
        }

    override suspend fun getFavoriteMembers(contentType: ContentType, groupId: Long): List<Long> =
        when (contentType) {
            ContentType.MANGA -> queries.mangaFavoriteMembers(groupId).awaitAsList()
            ContentType.NOVELS -> queries.novelFavoriteMembers(groupId).awaitAsList()
            ContentType.ALL -> error(ALL_UNSUPPORTED)
        }

    override suspend fun createGroup(contentType: ContentType, entryIds: List<Long>): Long? {
        val distinct = entryIds.distinct()
        if (distinct.size < 2) return null
        return database.transactionWithResult {
            queries.insertGroup(contentType.toDbValue())
            val groupId = queries.selectLastInsertedRowId().awaitAsOne()
            distinct.forEach { insertMember(contentType, groupId, it) }
            showGroup(contentType, groupId)
            groupId
        }
    }

    override suspend fun getAllMemberships(contentType: ContentType): Map<Long, Long> =
        when (contentType) {
            ContentType.MANGA -> queries.allMangaMemberships { id, groupId -> id to groupId }.awaitAsList().toMap()
            ContentType.NOVELS -> queries.allNovelMemberships { id, groupId -> id to groupId }.awaitAsList().toMap()
            ContentType.ALL -> error(ALL_UNSUPPORTED)
        }

    override fun getAllMembershipsAsFlow(contentType: ContentType): Flow<Map<Long, Long>> =
        when (contentType) {
            ContentType.MANGA -> queries.allMangaMemberships { id, groupId -> id to groupId }
                .subscribeToList().map { it.toMap() }
            ContentType.NOVELS -> queries.allNovelMemberships { id, groupId -> id to groupId }
                .subscribeToList().map { it.toMap() }
            ContentType.ALL -> error(ALL_UNSUPPORTED)
        }

    override fun getLibraryMembershipsAsFlow(contentType: ContentType): Flow<Map<Long, Long>> =
        when (contentType) {
            ContentType.MANGA -> queries.libraryMangaMemberships { id, groupId -> id to groupId }
                .subscribeToList().map { it.toMap() }
            ContentType.NOVELS -> queries.libraryNovelMemberships { id, groupId -> id to groupId }
                .subscribeToList().map { it.toMap() }
            ContentType.ALL -> error(ALL_UNSUPPORTED)
        }

    override fun getOverrideRankingsAsFlow(contentType: ContentType): Flow<Map<Long, List<Long>>> =
        when (contentType) {
            // Rows arrive already in (group, source_priority) order, so groupBy preserves the trunk order.
            ContentType.MANGA -> queries.mangaOverrideRankings { groupId, mangaId -> groupId to mangaId }
                .subscribeToList().map { rows -> rows.groupBy({ it.first }, { it.second }) }
            ContentType.NOVELS -> queries.novelOverrideRankings { groupId, novelId -> groupId to novelId }
                .subscribeToList().map { rows -> rows.groupBy({ it.first }, { it.second }) }
            ContentType.ALL -> error(ALL_UNSUPPORTED)
        }

    override suspend fun getRankedMangaMembers(groupId: Long?): List<RankedMember<Long>> {
        val mapper = { group: Long, mangaId: Long, source: Long, override: Long, revision: Long? ->
            RankedMember(group, mangaId, source, override == 1L, revision ?: 0L)
        }
        val members =
            if (groupId == null) queries.rankedMangaMembers(mapper) else queries.rankedMangaMembersOf(groupId, mapper)
        return members.awaitAsList()
    }

    override suspend fun getRankedNovelMembers(groupId: Long?): List<RankedMember<String>> {
        val mapper = { group: Long, novelId: Long, source: String, override: Long, revision: Long? ->
            RankedMember(group, novelId, source, override == 1L, revision ?: 0L)
        }
        val members =
            if (groupId == null) queries.rankedNovelMembers(mapper) else queries.rankedNovelMembersOf(groupId, mapper)
        return members.awaitAsList()
    }

    override fun getMangaMemberCoversAsFlow(): Flow<List<MemberCover<Long>>> =
        queries.libraryMangaMemberCovers { id, groupId, source, url, lastModified ->
            MemberCover(id, groupId, source, url, lastModified)
        }.subscribeToList()

    override fun getNovelMemberCoversAsFlow(): Flow<List<MemberCover<String>>> =
        queries.libraryNovelMemberCovers { id, groupId, source, url, lastModified ->
            MemberCover(id, groupId, source, url, lastModified)
        }.subscribeToList()

    override suspend fun merge(contentType: ContentType, ids: List<Long>): Long? {
        val distinct = ids.distinct()
        if (distinct.size < 2) return null
        return database.transactionWithResult { absorb(contentType, distinct) }
    }

    override suspend fun materializeGroup(
        contentType: ContentType,
        orderedMemberIds: List<Long>,
        overrideSourceRanking: Boolean,
    ): Long? {
        val distinct = orderedMemberIds.distinct()
        if (distinct.size < 2) return null
        return database.transactionWithResult {
            // Unlike a merge, this states the WHOLE truth about the group it produces, so every prior
            // group of these members goes rather than being folded in. That is what makes undoing a
            // split exact: one writer decides the membership, the order and the flag together,
            // instead of a merge deciding them and a second call correcting the result.
            groupIdsForMembers(contentType, distinct).forEach { queries.deleteGroup(it) }
            queries.insertGroup(contentType.toDbValue())
            val groupId = queries.selectLastInsertedRowId().awaitAsOne()
            distinct.forEachIndexed { index, id -> insertMember(contentType, groupId, id, index.toLong()) }
            if (overrideSourceRanking) queries.setOverrideSourceRanking(override = 1L, groupId = groupId)
            groupId
        }
    }

    /**
     * Fold [ids], and every group they already belong to, into one group; returns it. Caller supplies
     * the transaction. The surviving group row is REUSED, never rebuilt, so every group-owned column
     * survives by construction. The survivor is the group of the first id that has one, and an
     * absorbed group loses its own flag. Its members keep their order and arrivals are APPENDED, so
     * argument order decides the order only for a group that never had one. To state a whole group
     * outright, order and flag together, use [materializeGroup].
     */
    private suspend fun absorb(contentType: ContentType, ids: List<Long>): Long {
        val survivorId = ids.firstNotNullOfOrNull { getGroupId(contentType, it) }
        val kept = survivorId?.let { getMembers(contentType, it) }.orEmpty()
        val keptSet = kept.toHashSet()
        val order = kept + arrivalOrder(contentType, ids).filterNot { it in keptSet }

        val groupId = survivorId ?: run {
            queries.insertGroup(contentType.toDbValue())
            queries.selectLastInsertedRowId().awaitAsOne()
        }
        absorbedGroups(contentType, ids, into = groupId).forEach { queries.deleteGroup(it) }
        // Priorities are rewritten across the whole group, which also closes the holes a removal
        // leaves behind, so a later default-priority insert cannot land in the middle of the order.
        order.forEachIndexed { index, id ->
            if (id in keptSet) {
                setMemberPriority(contentType, id, index.toLong())
            } else {
                insertMember(contentType, groupId, id, index.toLong())
            }
        }
        if (order.size > kept.size) showGroup(contentType, groupId)
        return groupId
    }

    /**
     * The order arrivals are appended in: each named id, followed by the members it brings along from
     * its own group in that group's order. A NAMED id keeps its argument position rather than being
     * pulled forward by its group, so a caller naming members in a meaningful order gets it.
     */
    private suspend fun arrivalOrder(contentType: ContentType, ids: List<Long>): List<Long> {
        val named = ids.toHashSet()
        val ordered = LinkedHashSet<Long>()
        ids.forEach { id ->
            if (!ordered.add(id)) return@forEach
            val groupId = getGroupId(contentType, id) ?: return@forEach
            getMembers(contentType, groupId).forEach { member ->
                if (member !in named) ordered.add(member)
            }
        }
        return ordered.toList()
    }

    /** The group rows [ids] drag in that are not the survivor: emptied by the absorb, so deleted. */
    private suspend fun absorbedGroups(contentType: ContentType, ids: List<Long>, into: Long): List<Long> =
        groupIdsForMembers(contentType, ids).filterNot { it == into }

    override suspend fun removeFromGroup(contentType: ContentType, targetIds: List<Long>): List<Long> {
        if (targetIds.isEmpty()) return emptyList()
        return database.transactionWithResult {
            val groupId = targetIds.firstNotNullOfOrNull { getGroupId(contentType, it) }
                ?: return@transactionWithResult emptyList()
            val targetSet = targetIds.toHashSet()
            val survivors = getMembers(contentType, groupId).filter { it !in targetSet }
            targetIds.forEach { deleteMember(contentType, it) }
            if (survivors.size < 2) queries.deleteGroup(groupId)
            survivors
        }
    }

    override suspend fun replaceInGroup(
        contentType: ContentType,
        oldId: Long,
        newId: Long,
        onDissolve: suspend (memberIds: List<Long>) -> Unit,
    ) {
        database.transaction {
            val groupId = getGroupId(contentType, oldId) ?: return@transaction
            val before = getMembers(contentType, groupId)
            deleteMember(contentType, oldId)
            when (val newGroupId = getGroupId(contentType, newId)) {
                groupId -> {}
                // A swap, not a join: the target takes the outgoing member's place, its hide included.
                null -> insertMember(contentType, groupId, newId)
                // The new member brings its own group along, exactly as an absorb does: this group's
                // row survives and keeps its own ranking, the absorbed one's row goes. Its members
                // stay merged, so this is not a dissolve and the hook does not fire.
                else -> {
                    getMembers(contentType, newGroupId).forEach { member ->
                        deleteMember(contentType, member)
                        insertMember(contentType, groupId, member)
                    }
                    showGroup(contentType, groupId)
                    queries.deleteGroup(newGroupId)
                }
            }
            // A group of one is not a group. Migrating onto a sibling of the same group leaves the
            // target alone in it, and an empty group is left by a replace inside a pair; both are
            // dissolved here, matching removeFromGroup. This one IS a break-up, so the hook runs
            // with the group as it stood, while its members are still favorited.
            val remaining = getMembers(contentType, groupId)
            if (remaining.size < 2) {
                onDissolve(before)
                queries.deleteGroup(groupId)
                return@transaction
            }
            // The arriving member takes the outgoing one's slot: a migration swaps one source for
            // another, it does not re-rank the group. A fresh row otherwise sorts last (default
            // priority, higher rowid), so migrating the trunk quietly demoted it to the bottom.
            val beforeSet = before.toHashSet()
            val arrived = remaining.filterNot { it in beforeSet }
            val remainingSet = remaining.toHashSet()
            writeOrder(
                contentType,
                before.flatMap { member ->
                    when {
                        member == oldId -> arrived
                        member in remainingSet -> listOf(member)
                        else -> emptyList()
                    }
                },
            )
        }
    }

    override suspend fun dissolve(contentType: ContentType, entryId: Long) {
        database.transaction {
            val groupId = getGroupId(contentType, entryId) ?: return@transaction
            queries.deleteGroup(groupId)
        }
    }

    override suspend fun clearAll(contentType: ContentType) {
        queries.deleteGroupsByContentType(contentType.toDbValue())
    }

    override suspend fun setSourceOrder(contentType: ContentType, groupId: Long, orderedMemberIds: List<Long>) {
        database.transaction {
            // Scoped to the group being ordered. Priorities are written by ENTRY id, so an id that
            // has since moved elsewhere (a manage-sources dialog left open while a background
            // migration re-homed one of its rows) would otherwise be re-ranked inside its new group
            // while this group's flag was the one flipped, leaving two groups inconsistent.
            val members = getMembers(contentType, groupId)
            // A member off the library is not in the dialog, and keeping its old priority would rank it among, or
            // above, the ones the user just ordered once it is added again. It goes last.
            writeOrder(contentType, orderedMemberIds.filter { it in members } + (members - orderedMemberIds.toSet()))
            queries.setOverrideSourceRanking(override = 1L, groupId = groupId)
        }
    }

    /** Persist [orderedMemberIds] as source_priority 0..n-1, making the order explicit instead of
     *  leaving it to the rowid tiebreak that any later insert would land in the middle of. */
    private suspend fun writeOrder(contentType: ContentType, orderedMemberIds: List<Long>) {
        orderedMemberIds.forEachIndexed { index, id -> setMemberPriority(contentType, id, index.toLong()) }
    }

    override suspend fun clearSourceOrder(contentType: ContentType, groupId: Long) {
        database.transaction {
            getMembers(contentType, groupId).forEach { setMemberPriority(contentType, it, DEFAULT_SOURCE_PRIORITY) }
            queries.setOverrideSourceRanking(override = 0L, groupId = groupId)
        }
    }

    private suspend fun setMemberPriority(contentType: ContentType, entryId: Long, priority: Long) {
        when (contentType) {
            ContentType.MANGA -> queries.setMangaMemberPriority(priority, entryId)
            ContentType.NOVELS -> queries.setNovelMemberPriority(priority, entryId)
            ContentType.ALL -> error(ALL_UNSUPPORTED)
        }
    }

    private suspend fun groupIdsForMembers(contentType: ContentType, ids: List<Long>): List<Long> =
        when (contentType) {
            ContentType.MANGA -> queries.mangaGroupIdsForMembers(ids).awaitAsList()
            ContentType.NOVELS -> queries.novelGroupIdsForMembers(ids).awaitAsList()
            ContentType.ALL -> error(ALL_UNSUPPORTED)
        }

    private suspend fun deleteMember(contentType: ContentType, entryId: Long) {
        when (contentType) {
            ContentType.MANGA -> queries.deleteMangaMember(entryId)
            ContentType.NOVELS -> queries.deleteNovelMember(entryId)
            ContentType.ALL -> error(ALL_UNSUPPORTED)
        }
    }

    /**
     * A genuine join shows the whole group, so a hidden group cannot swallow the entry that joined it.
     * Only the joins call this: [materializeGroup] puts back a group that already existed (undo split,
     * restore) and keeps its hide. Clears the same rows as the group clause of library_hidden.sq's
     * favourite triggers, which LibraryHiddenTest pins. Runs inside the caller's transaction.
     */
    private suspend fun showGroup(contentType: ContentType, groupId: Long) {
        when (contentType) {
            ContentType.MANGA -> database.library_hiddenQueries.showMangaGroup(groupId)
            ContentType.NOVELS -> database.library_hiddenQueries.showNovelGroup(groupId)
            ContentType.ALL -> error(ALL_UNSUPPORTED)
        }
    }

    private suspend fun insertMember(
        contentType: ContentType,
        groupId: Long,
        entryId: Long,
        priority: Long = DEFAULT_SOURCE_PRIORITY,
    ) {
        when (contentType) {
            ContentType.MANGA -> queries.insertMangaMember(groupId, entryId, priority)
            ContentType.NOVELS -> queries.insertNovelMember(groupId, entryId, priority)
            ContentType.ALL -> error(ALL_UNSUPPORTED)
        }
    }

    private fun mapGroup(overrideSourceRanking: Long) = MergeGroup(overrideSourceRanking = overrideSourceRanking != 0L)

    companion object {
        private const val DEFAULT_SOURCE_PRIORITY = 0L
        private const val ALL_UNSUPPORTED = "ContentType.ALL is not a valid merge-group type"
    }
}
