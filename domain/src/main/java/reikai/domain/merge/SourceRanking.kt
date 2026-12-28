package reikai.domain.merge

import reikai.domain.chapter.ChapterLanguage
import reikai.domain.chapter.ChapterNumberOverride
import reikai.domain.chapter.CopyMark
import reikai.domain.chapter.toStoredValue

/**
 * Where a merge group's ranking puts [memberId] before any chapter is counted: its position in the
 * group's own override when there is one, else its source's position in the global preferred list,
 * else [Int.MAX_VALUE], leaving chapter coverage to decide. Both stitchers rank by this, and so does
 * [rankingStamps], so the stored stitch cannot be checked against a different rule than built it.
 */
fun <S> sourcePriority(memberId: Long, sourceId: S?, preferredSourceIds: List<S>, memberRanking: List<Long>): Int {
    val position = if (memberRanking.isNotEmpty()) {
        memberRanking.indexOf(memberId)
    } else {
        sourceId?.let(preferredSourceIds::indexOf) ?: -1
    }
    return position.takeIf { it >= 0 } ?: Int.MAX_VALUE
}

/**
 * The order a merge group's members lead in, trunk first: [sourcePriority], then the most chapters,
 * then the lowest id. Both stitchers and both library collapses sort by it, so the library row cannot
 * lead on a different member than the stored stitch. [chapterCount] must be the stitch's own count:
 * with no ranking set every member ties on priority, and the count alone decides.
 */
fun <T> trunkOrder(priority: (T) -> Int, chapterCount: (T) -> Long, id: (T) -> Long): Comparator<T> =
    compareBy(priority).thenByDescending(chapterCount).thenBy(id)

/**
 * A merge group's members in [trunkOrder]. The first is the library lead, the member the library row
 * leads on: both library collapses and the library list export pick through here, so the export writes a
 * series under the member, and so the Edit info, the library shows. The rest is the order the row's
 * cover falls back in ([coverFallbacks]).
 */
fun <T, S> libraryRanking(
    members: List<T>,
    memberRanking: List<Long>,
    preferredSourceIds: List<S>,
    id: (T) -> Long,
    sourceId: (T) -> S?,
    chapterCount: (T) -> Long,
): List<T> = members.sortedWith(
    trunkOrder({ sourcePriority(id(it), sourceId(it), preferredSourceIds, memberRanking) }, chapterCount, id),
)

/**
 * The members whose covers a merged series falls back to, in [members]' order, when the cover of the
 * member keyed [shown] is missing or fails to load. Its own cover goes first because it carries the
 * user's custom cover and edited cover address. The fallback is drawn only, never stored.
 */
fun <T, K> coverFallbacks(shown: K, members: List<T>, key: (T) -> K): List<T> = members.filter { key(it) != shown }

/**
 * [ranked] in the order a stitch walks it: a member with no chapters moves last, so the stitch starts
 * at the first member that has any. Only the stitch skips it; the library row and the manage-sources
 * badge still lead on the ranked member, since that is the ranking the user chose.
 */
fun <T> stitchOrder(ranked: List<T>, hasChapters: (T) -> Boolean): List<T> = ranked.sortedBy { !hasChapters(it) }

/** One member of a group with what [GroupRanking] ordered it by. */
class RankedGroupMember<C>(val memberId: Long, val chapters: List<C>, val priority: Int, val chapterCount: Long)

/**
 * A merge group's ranking for one content type, over its chapter [C] and source id [S]. [chapterCount]
 * is the stitch's own count: manga's distinct recognized numbers, novels' rows.
 */
class GroupRanking<C, S>(private val chapterCount: (List<C>) -> Long) {

    /** The members in [trunkOrder], which the manage-sources dialog shows: see [stitchOrder]. */
    fun rank(
        chaptersByMember: Map<Long, List<C>>,
        sourceIdByMember: Map<Long, S>,
        preferredSourceIds: List<S>,
        memberRanking: List<Long>,
    ): List<RankedGroupMember<C>> = chaptersByMember.entries
        .map { (memberId, chapters) ->
            val priority = sourcePriority(memberId, sourceIdByMember[memberId], preferredSourceIds, memberRanking)
            RankedGroupMember(memberId, chapters, priority, chapterCount(chapters))
        }
        .sortedWith(trunkOrder({ it.priority }, { it.chapterCount }, { it.memberId }))

    /** [memberIds] in [rank]'s order, each read through [chaptersOf] and [sourceOf]: the manage-sources rows. */
    suspend fun rankIds(
        memberIds: List<Long>,
        chaptersOf: suspend (Long) -> List<C>,
        sourceOf: suspend (Long) -> S,
        preferredSourceIds: List<S>,
        memberRanking: List<Long>,
    ): List<Long> {
        val chapters = memberIds.associateWith { chaptersOf(it) }
        return rank(
            chapters,
            memberIds.associateWith {
                sourceOf(it)
            },
            preferredSourceIds,
            memberRanking,
        ).map { it.memberId }
    }

    /** The members as the stitch walks them, trunk first. */
    fun walkOrder(
        chaptersByMember: Map<Long, List<C>>,
        sourceIdByMember: Map<Long, S>,
        preferredSourceIds: List<S>,
        memberRanking: List<Long>,
    ): List<RankedGroupMember<C>> =
        stitchOrder(rank(chaptersByMember, sourceIdByMember, preferredSourceIds, memberRanking)) {
            it.chapters.isNotEmpty()
        }
}

/** One library member of a merge group and what ranks it. Rows of a group arrive in its own member
 *  order, which is the override order whenever [overridden] is set. */
class RankedMember<S>(
    val groupId: Long,
    val memberId: Long,
    val sourceId: S,
    val overridden: Boolean,
    val matchRevision: Long = 0,
)

/**
 * The part of each group's ranking that no chapter decides, as a value the stored stitch is stamped
 * with, so a reorder or a preferred-source change reads as stale the way a new chapter does. Members
 * are listed in tiers of equal priority, best first, since only that order reaches the stitch: two
 * rankings that order the members alike stamp alike, whichever list they came from, so a preference
 * edit that moves none of a group's members restitches nothing.
 */
fun <S> rankingStamps(members: List<RankedMember<S>>, preferredSourceIds: List<S>): Map<Long, String> =
    members.groupBy { it.groupId }.mapValues { (_, group) ->
        val memberRanking = if (group.first().overridden) group.map { it.memberId } else emptyList()
        group
            .groupBy({ sourcePriority(it.memberId, it.sourceId, preferredSourceIds, memberRanking) }, { it.memberId })
            .toSortedMap()
            .values
            .joinToString(";", prefix = "2:${group.first().matchRevision}:") { tier -> tier.sorted().joinToString(",") }
    }

/**
 * These [rankingStamps] with each group's copy [marks] in them, by owner then url: the user's word on which
 * chapters match is an input of the stitch no chapter row records, so a changed mark has to read as stale too.
 */
fun Map<Long, String>.withCopyMarks(
    members: List<RankedMember<*>>,
    marks: Map<Long, Map<String, CopyMark>>,
): Map<Long, String> =
    withInputs("#", members, marks) { (url, mark) -> "${mark.toStoredValue()} $url" }

/** [withCopyMarks] for a novel's corrected numbers: one equal to the source's own, or carried on from a chapter
 *  before, changes the stitch and no chapter row. */
fun Map<Long, String>.withCorrections(
    members: List<RankedMember<*>>,
    corrections: Map<Long, Map<String, ChapterNumberOverride>>,
): Map<Long, String> = withInputs("~", members, corrections) { (url, override) -> "${override.number} $url" }

/** A source can change language after an extension update without any chapter row changing. */
fun <S> Map<Long, String>.withLanguages(
    members: List<RankedMember<S>>,
    languages: Map<S, ChapterLanguage>,
): Map<Long, String> {
    val byGroup = members.groupBy { it.groupId }
    return mapValues { (groupId, stamp) ->
        val codes = byGroup.getValue(groupId).mapNotNull { member ->
            languages[member.sourceId]?.code?.let { "${member.memberId}:${it.length}:$it" }
        }
        if (codes.isEmpty()) stamp else stamp + codes.sorted().joinToString(",", prefix = "|lang:")
    }
}

private fun <T> Map<Long, String>.withInputs(
    separator: String,
    members: List<RankedMember<*>>,
    byOwner: Map<Long, Map<String, T>>,
    describe: (Map.Entry<String, T>) -> String,
): Map<Long, String> {
    val owners = members.filter { !byOwner[it.memberId].isNullOrEmpty() }.groupBy({ it.groupId }, { it.memberId })
    return mapValues { (groupId, stamp) ->
        val listed = owners[groupId]?.flatMap { owner -> byOwner.getValue(owner).map { "$owner ${describe(it)}" } }
            ?: return@mapValues stamp
        "$stamp$separator${listed.sorted().hashCode()}"
    }
}
