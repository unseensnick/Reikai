package reikai.domain.novel

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoSet
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import reikai.domain.chapter.ChapterCopyMarkRepository
import reikai.domain.chapter.ChapterNumberOverrideRepository
import reikai.domain.chapter.CopyMark
import reikai.domain.chapter.byChapterId
import reikai.domain.chapter.loadedMarks
import reikai.domain.library.ContentType
import reikai.domain.library.ReikaiLibraryPreferences
import reikai.domain.library.StoredType
import reikai.domain.merge.MergeGroupRepository
import reikai.domain.merge.MergedChapterUnitRepository.GroupStitch
import reikai.domain.merge.MergedGroupStitcher
import reikai.domain.merge.RankedMember
import reikai.domain.merge.rankingStamps
import reikai.domain.merge.storedUnitsOf
import reikai.domain.merge.withCopyMarks
import reikai.domain.novel.model.NovelChapter

/**
 * The novel half of keeping a merge group's stored stitch current. Twin of
 * [reikai.domain.manga.MangaGroupStitcher], pinned by MergedTrunkConformanceTest,
 * MergedStitchReconcileTest and TrackedChapterNumberConformanceTest; the novel stitch reads no scanlator
 * filter and has no gallery notion, so this side only differs in where the chapters and the source
 * ranking come from.
 */
@Inject
@SingleIn(AppScope::class)
@ContributesIntoSet(AppScope::class)
class NovelGroupStitcher(
    private val mergeGroupRepository: MergeGroupRepository,
    private val novelRepository: NovelRepository,
    private val chapterRepository: NovelChapterRepository,
    private val mergeManager: NovelMergeManager,
    private val reikaiLibraryPreferences: ReikaiLibraryPreferences,
    private val chapterNumberOverrides: ChapterNumberOverrideRepository,
    private val copyMarks: ChapterCopyMarkRepository,
) : MergedGroupStitcher {

    override val contentType = ContentType.NOVELS

    override suspend fun stitch(groupId: Long): GroupStitch {
        val group = load(groupId) ?: return GroupStitch(emptyList(), emptyMap())
        val merged = NovelChapterAggregation.merge(
            group.chaptersByNovel,
            group.sourceIdByNovel,
            reikaiLibraryPreferences.preferredNovelSources.get(),
            group.memberRanking,
            group.corrections,
            copyMarks.loadedMarks(StoredType.NOVELS, group.chaptersByNovel.keys)
                .byChapterId(group.chaptersByNovel.values.flatten(), { it.novelId }, { it.url }, { it.id }),
        )
        val units = storedUnitsOf(
            chapters = group.chaptersByNovel.values.flatten(),
            merged = merged,
            id = { it.id },
            name = { it.name },
            number = { it.chapterNumber },
            order = { it.sourceOrder },
        )
        // No counts: the novel stitch ranks members on row count, which the library row already carries.
        return GroupStitch(units, recognizedCounts = emptyMap())
    }

    override suspend fun trunkNumbers(groupId: Long): Map<Long, Double> {
        val group = load(groupId) ?: return emptyMap()
        val trunk = NovelChapterAggregation.ranking.walkOrder(
            group.chaptersByNovel,
            group.sourceIdByNovel,
            reikaiLibraryPreferences.preferredNovelSources.get(),
            group.memberRanking,
        ).firstOrNull()?.memberId
        return group.chaptersByNovel[trunk].orEmpty().associate { it.id to it.chapterNumber }
    }

    override suspend fun rankings(): Map<Long, String> =
        stamps(mergeGroupRepository.getRankedNovelMembers(), copyMarks.loadedMarks(StoredType.NOVELS))

    // Narrowed before the stamps, so one group's check reads no other group's marks
    override suspend fun ranking(groupId: Long): String? {
        val members = mergeGroupRepository.getRankedNovelMembers().filter { it.groupId == groupId }
        return stamps(members, copyMarks.loadedMarks(StoredType.NOVELS, members.map { it.memberId }))[groupId]
    }

    private fun stamps(
        members: List<RankedMember<String>>,
        marks: Map<Long, Map<String, CopyMark>>,
    ): Map<Long, String> =
        rankingStamps(members, reikaiLibraryPreferences.preferredNovelSources.get())
            .withCopyMarks(members, marks)

    private class Inputs(
        val chaptersByNovel: Map<Long, List<NovelChapter>>,
        val sourceIdByNovel: Map<Long, String>,
        val memberRanking: List<Long>,
        /** The user's corrected numbers by chapter id. The names the stitch pairs on still show the source's. */
        val corrections: Map<Long, Double>,
    )

    private suspend fun load(groupId: Long): Inputs? {
        val members = mergeGroupRepository.getFavoriteMembers(contentType, groupId)
        if (members.isEmpty()) return null
        val chapters = members.associateWith { chapterRepository.getByNovelId(it) }
        val overrides = chapterNumberOverrides.getByOwners(StoredType.NOVELS, members)
        return Inputs(
            chaptersByNovel = chapters,
            sourceIdByNovel = members.associateWith { novelRepository.getById(it)?.source.orEmpty() },
            // Any member resolves the group for its per-group ranking override (empty = none).
            memberRanking = mergeManager.overrideRankingMemberIds(members.first()),
            corrections = chapters.flatMap { (novelId, own) ->
                own.mapNotNull { chapter -> overrides[novelId]?.get(chapter.url)?.let { chapter.id to it.number } }
            }.toMap(),
        )
    }
}
